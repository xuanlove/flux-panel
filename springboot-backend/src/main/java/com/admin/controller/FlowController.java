package com.admin.controller;

import com.admin.common.dto.FlowDto;
import com.admin.common.dto.GostConfigDto;
import com.admin.common.task.CheckGostConfigAsync;
import com.admin.common.utils.AESCrypto;
import com.admin.common.utils.GostUtil;
import com.admin.entity.*;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.web.bind.annotation.*;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 流量上报控制器
 * 处理节点上报的流量数据，更新用户和隧道的流量统计
 * <p>
 * 主要功能：
 * 1. 接收并处理节点上报的流量数据
 * 2. 更新转发、用户和隧道的流量统计
 * 3. 检查用户总流量限制，超限时暂停所有服务
 * 4. 检查隧道流量限制，超限时暂停对应服务
 * 5. 检查用户到期时间，到期时暂停所有服务
 * 6. 检查隧道权限到期时间，到期时暂停对应服务
 * 7. 检查用户状态，状态不为1时暂停所有服务
 * 8. 检查转发状态，状态不为1时暂停对应转发
 * 9. 检查用户隧道权限状态，状态不为1时暂停对应转发
 * <p>
 * 并发安全解决方案：
 * 1. 使用UpdateWrapper进行数据库层面的原子更新操作，避免读取-修改-写入的竞态条件
 * 2. 使用分段锁确保同一用户/隧道的流量更新串行执行
 */
@RestController
@RequestMapping("/flow")
@CrossOrigin
@Slf4j
public class FlowController extends BaseController {

    // 常量定义
    private static final String SUCCESS_RESPONSE = "ok";
    private static final String DEFAULT_USER_TUNNEL_ID = "0";
    private static final long BYTES_TO_GB = 1024L * 1024L * 1024L;

    // 分段锁，避免为每个 ID 创建锁对象导致内存无限增长
    private static final Object[] LOCK_STRIPES = new Object[256];

    static {
        for (int i = 0; i < LOCK_STRIPES.length; i++) {
            LOCK_STRIPES[i] = new Object();
        }
    }

    // 缓存加密器实例，避免重复创建
    private static final ConcurrentHashMap<String, AESCrypto> CRYPTO_CACHE = new ConcurrentHashMap<>();

    @Resource
    CheckGostConfigAsync checkGostConfigAsync;

    /**
     * 加密消息包装器
     */
    public static class EncryptedMessage {
        private boolean encrypted;
        private String data;
        private Long timestamp;

        public boolean isEncrypted() {
            return encrypted;
        }

        public void setEncrypted(boolean encrypted) {
            this.encrypted = encrypted;
        }

        public String getData() {
            return data;
        }

        public void setData(String data) {
            this.data = data;
        }

        public Long getTimestamp() {
            return timestamp;
        }

        public void setTimestamp(Long timestamp) {
            this.timestamp = timestamp;
        }
    }

    @PostMapping("/config")
    public String config(@RequestBody String rawData, String secret) {
        Node node = nodeService.getOne(new QueryWrapper<Node>().eq("secret", secret));
        if (node == null) {
            return SUCCESS_RESPONSE;
        }

        try {
            // 解密数据（强制加密并校验时间戳）
            String decryptedData = decryptIfNeeded(rawData, secret);

            // 解析为GostConfigDto
            GostConfigDto gostConfigDto = JSON.parseObject(decryptedData, GostConfigDto.class);
            checkGostConfigAsync.cleanNodeConfigs(node.getId().toString(), gostConfigDto);

            log.debug("🔓 节点 {} 配置数据接收成功", node.getId());

        } catch (Exception e) {
            log.error("处理节点 {} 配置数据失败: {}", node.getId(), e.getMessage());
        }

        return SUCCESS_RESPONSE;
    }

    @RequestMapping("/test")
    public String test() {
        return "test";
    }

    /**
     * 处理流量数据上报
     *
     * @param rawData 原始数据（加密格式）
     * @param secret  节点密钥
     * @return 处理结果
     */
    @RequestMapping("/upload")
    public String uploadFlowData(@RequestBody String rawData, String secret) {
        // 1. 验证节点权限
        if (!isValidNode(secret)) {
            return SUCCESS_RESPONSE;
        }

        // 2. 解密数据（强制加密并校验时间戳）
        String decryptedData = decryptIfNeeded(rawData, secret);

        // 3. 解析为FlowDto
        FlowDto flowDataList = JSONObject.parseObject(decryptedData, FlowDto.class);
        if (flowDataList == null || flowDataList.getN() == null) {
            return SUCCESS_RESPONSE;
        }
        if (Objects.equals(flowDataList.getN(), "web_api")) {
            return SUCCESS_RESPONSE;
        }

        // 4. 处理流量数据
        log.debug("节点上报流量数据{}", flowDataList);
        return processFlowData(flowDataList);
    }

    /**
     * 解密消息：要求消息必须为加密格式，并校验时间戳（防止明文回退与过期消息）
     */
    private String decryptIfNeeded(String rawData, String secret) {
        if (rawData == null || rawData.trim().isEmpty()) {
            throw new IllegalArgumentException("数据不能为空");
        }

        EncryptedMessage encryptedMessage;
        try {
            encryptedMessage = JSON.parseObject(rawData, EncryptedMessage.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("消息格式错误");
        }

        if (encryptedMessage == null || !encryptedMessage.isEncrypted() || encryptedMessage.getData() == null) {
            throw new IllegalArgumentException("未加密的消息已被拒绝");
        }

        AESCrypto.validateTimestamp(encryptedMessage.getTimestamp());

        AESCrypto crypto = getOrCreateCrypto(secret);
        if (crypto == null) {
            throw new IllegalStateException("无法创建解密器");
        }
        try {
            return crypto.decryptString(encryptedMessage.getData());
        } catch (Exception e) {
            throw new IllegalArgumentException("消息解密失败");
        }
    }

    /**
     * 获取或创建加密器实例
     */
    private AESCrypto getOrCreateCrypto(String secret) {
        return CRYPTO_CACHE.computeIfAbsent(secret, AESCrypto::create);
    }

    /**
     * 处理流量数据的核心逻辑
     */
    private String processFlowData(FlowDto flowDataList) {
        String[] serviceIds = parseServiceName(flowDataList.getN());
        if (serviceIds.length < 3) {
            log.debug("忽略格式无效的流量上报: {}", flowDataList.getN());
            return SUCCESS_RESPONSE;
        }
        String forwardId = serviceIds[0];
        String userId = serviceIds[1];
        String userTunnelId = serviceIds[2];

        long forwardIdLong;
        try {
            forwardIdLong = Long.parseLong(forwardId);
        } catch (NumberFormatException e) {
            log.debug("忽略无效转发ID的流量上报: {}", flowDataList.getN());
            return SUCCESS_RESPONSE;
        }

        Forward forward = forwardService.getById(forwardIdLong);
        if (forward == null) {
            // 转发已不存在，忽略残留服务上报，避免继续计费
            log.debug("忽略不存在转发的流量上报: {}", flowDataList.getN());
            return SUCCESS_RESPONSE;
        }

        // 获取流量计费类型
        int flowType = getFlowType(forward);

        // 处理流量倍率及单双向计算
        FlowDto flowStats = filterFlowData(flowDataList, forward, flowType);

        // 先更新所有流量统计 - 确保流量数据的一致性
        updateForwardFlow(forwardId, flowStats);
        updateUserFlow(userId, flowStats);
        updateUserTunnelFlow(userTunnelId, flowStats);

        // 检查和服务暂停操作
        if (!Objects.equals(userTunnelId, DEFAULT_USER_TUNNEL_ID)) { // 非管理员的转发需要检测流量限制
            checkUserRelatedLimits(userId);
            checkUserTunnelRelatedLimits(userTunnelId, userId);
        }

        return SUCCESS_RESPONSE;
    }

    private void checkUserRelatedLimits(String userId) {
        // 重新查询用户以获取最新的流量数据
        User updatedUser = userService.getById(userId);
        if (updatedUser == null) {
            return;
        }

        // 检查用户总流量限制
        long userFlowLimit = nullToZero(updatedUser.getFlow()) * BYTES_TO_GB;
        long userCurrentFlow = nullToZero(updatedUser.getInFlow()) + nullToZero(updatedUser.getOutFlow());
        if (userFlowLimit <= userCurrentFlow) {
            pauseAllUserServices(userId);
            return;
        }

        // 检查用户到期时间
        if (updatedUser.getExpTime() != null && updatedUser.getExpTime() <= System.currentTimeMillis()) {
            pauseAllUserServices(userId);
            return;
        }

        // 检查用户状态
        if (updatedUser.getStatus() == null || updatedUser.getStatus() != 1) {
            pauseAllUserServices(userId);
        }
    }

    public void pauseAllUserServices(String userId) {
        List<Forward> forwardList = forwardService.list(new QueryWrapper<Forward>().eq("user_id", userId));
        pauseService(forwardList, userId);
    }

    public void checkUserTunnelRelatedLimits(String userTunnelId, String userId) {
        UserTunnel userTunnel = userTunnelService.getById(userTunnelId);
        if (userTunnel == null) {
            return;
        }
        long flow = nullToZero(userTunnel.getInFlow()) + nullToZero(userTunnel.getOutFlow());
        if (flow >= nullToZero(userTunnel.getFlow()) * BYTES_TO_GB) {
            pauseSpecificForward(userTunnel.getTunnelId(), userId);
            return;
        }

        if (userTunnel.getExpTime() != null && userTunnel.getExpTime() <= System.currentTimeMillis()) {
            pauseSpecificForward(userTunnel.getTunnelId(), userId);
            return;
        }

        if (userTunnel.getStatus() == null || userTunnel.getStatus() != 1) {
            pauseSpecificForward(userTunnel.getTunnelId(), userId);
        }
    }

    private void pauseSpecificForward(Integer tunnelId, String userId) {
        List<Forward> forwardList = forwardService.list(new QueryWrapper<Forward>()
                .eq("tunnel_id", tunnelId)
                .eq("user_id", userId));
        pauseService(forwardList, userId);
    }

    public void pauseService(List<Forward> forwardList, String userId) {
        for (Forward forward : forwardList) {
            if (forward.getStatus() != null && forward.getStatus() == 0) {
                continue; // 已暂停，避免重复下发
            }
            Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
            if (tunnel != null) {
                UserTunnel userTunnel = userTunnelService.getOne(new QueryWrapper<UserTunnel>()
                        .eq("user_id", forward.getUserId())
                        .eq("tunnel_id", forward.getTunnelId()));
                // 按每个转发自身的服务名暂停，避免误用当前上报转发的服务名
                String serviceName = buildServiceName(
                        String.valueOf(forward.getId()),
                        String.valueOf(forward.getUserId()),
                        userTunnel != null ? String.valueOf(userTunnel.getId()) : DEFAULT_USER_TUNNEL_ID);
                GostUtil.PauseService(tunnel.getInNodeId(), serviceName);
                if (tunnel.getType() == 2) {
                    GostUtil.PauseRemoteService(tunnel.getOutNodeId(), serviceName);
                }
            }
            forward.setStatus(0);
            forwardService.updateById(forward);
        }
    }

    private FlowDto filterFlowData(FlowDto flowDto, Forward forward, int flowType) {
        long originalD = flowDto.getD() == null ? 0L : flowDto.getD();
        long originalU = flowDto.getU() == null ? 0L : flowDto.getU();
        long newD = originalD;
        long newU = originalU;
        if (forward != null) {
            Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
            if (tunnel != null) {
                BigDecimal trafficRatio = tunnel.getTrafficRatio() == null ? BigDecimal.ONE : tunnel.getTrafficRatio();
                newD = BigDecimal.valueOf(originalD).multiply(trafficRatio).longValue();
                newU = BigDecimal.valueOf(originalU).multiply(trafficRatio).longValue();
            }
        }
        if (flowType == 1) {
            // 单向计费：仅统计上传流量，下载流量不计
            flowDto.setD(newD);
            flowDto.setU(0L);
        } else {
            // 双向计费：上传与下载均统计
            flowDto.setD(newD);
            flowDto.setU(newU);
        }
        return flowDto;
    }

    private int getFlowType(Forward forward) {
        int defaultFlowType = 2;
        if (forward == null) {
            return defaultFlowType;
        }
        Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
        if (tunnel == null) {
            return defaultFlowType;
        }
        return tunnel.getFlow();
    }

    private void updateForwardFlow(String forwardId, FlowDto flowStats) {
        synchronized (lockFor(forwardId)) {
            UpdateWrapper<Forward> updateWrapper = new UpdateWrapper<>();
            updateWrapper.eq("id", forwardId);
            updateWrapper.setSql("in_flow = in_flow + " + flowStats.getD());
            updateWrapper.setSql("out_flow = out_flow + " + flowStats.getU());

            forwardService.update(null, updateWrapper);
        }
    }

    private void updateUserFlow(String userId, FlowDto flowStats) {
        synchronized (lockFor(userId)) {
            UpdateWrapper<User> updateWrapper = new UpdateWrapper<>();
            updateWrapper.eq("id", userId);

            updateWrapper.setSql("in_flow = in_flow + " + flowStats.getD());
            updateWrapper.setSql("out_flow = out_flow + " + flowStats.getU());

            userService.update(null, updateWrapper);
        }
    }

    private void updateUserTunnelFlow(String userTunnelId, FlowDto flowStats) {
        if (Objects.equals(userTunnelId, DEFAULT_USER_TUNNEL_ID)) {
            return; // 默认隧道不需要更新，返回成功
        }

        synchronized (lockFor(userTunnelId)) {
            UpdateWrapper<UserTunnel> updateWrapper = new UpdateWrapper<>();
            updateWrapper.eq("id", userTunnelId);
            updateWrapper.setSql("in_flow = in_flow + " + flowStats.getD());
            updateWrapper.setSql("out_flow = out_flow + " + flowStats.getU());
            userTunnelService.update(null, updateWrapper);
        }
    }

    private Object lockFor(String key) {
        int hash = key == null ? 0 : key.hashCode() & 0x7fffffff;
        return LOCK_STRIPES[hash % LOCK_STRIPES.length];
    }

    private long nullToZero(Long value) {
        return value == null ? 0L : value;
    }

    private boolean isValidNode(String secret) {
        if (secret == null || secret.isEmpty()) {
            return false;
        }
        int nodeCount = nodeService.count(new QueryWrapper<Node>().eq("secret", secret));
        return nodeCount > 0;
    }

    private String[] parseServiceName(String serviceName) {
        return serviceName.split("_");
    }

    private String buildServiceName(String forwardId, String userId, String userTunnelId) {
        return forwardId + "_" + userId + "_" + userTunnelId;
    }
}
