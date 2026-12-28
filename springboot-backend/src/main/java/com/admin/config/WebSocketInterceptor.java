package com.admin.config;


import com.admin.common.utils.JwtUtil;
import com.admin.entity.Node;
import com.admin.entity.User;
import com.admin.service.NodeService;
import com.admin.service.UserService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.support.HttpSessionHandshakeInterceptor;

import javax.annotation.Resource;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Objects;


@Configuration
@Slf4j
public class WebSocketInterceptor extends HttpSessionHandshakeInterceptor {

    @Resource
    NodeService nodeService;

    @Resource
    UserService userService;

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler, Exception ex) {

    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler, Map<String, Object> attributes) throws Exception {
        ServletServerHttpRequest serverHttpRequest = (ServletServerHttpRequest) request;
        String secret = serverHttpRequest.getServletRequest().getParameter("secret");
        String type = serverHttpRequest.getServletRequest().getParameter("type");
        String version = serverHttpRequest.getServletRequest().getParameter("version");
        String http = serverHttpRequest.getServletRequest().getParameter("http");
        String tls = serverHttpRequest.getServletRequest().getParameter("tls");
        String socks = serverHttpRequest.getServletRequest().getParameter("socks");
        if (Objects.equals(type, "1")) {
            log.info("节点连接请求: version={}, IP={}", version, getClientIp(request));
            Node node = nodeService.getOne(new QueryWrapper<Node>().eq("secret", secret));
            if (node == null) {
                log.info("节点验证失败：未找到匹配的secret");
                return false;
            }
            attributes.put("id", node.getId());
            attributes.put("nodeSecret", secret);
            attributes.put("nodeVersion", version);
            attributes.put("http", http);
            attributes.put("tls", tls);
            attributes.put("socks", socks);
            log.info("节点 {} 通过验证，版本: {}", node.getId(), version);
            // 不在这里更新状态，等到连接建立后再统一更新
        } else {
            // 管理员监控通道：仅允许有效且为管理员角色的 token 建立连接
            if (secret == null || !JwtUtil.validateToken(secret)) {
                return false;
            }
            Long userId;
            try {
                userId = JwtUtil.getUserIdFromToken(secret);
            } catch (Exception e) {
                return false;
            }
            User user = userService.getById(userId);
            if (user == null || user.getStatus() == null || user.getStatus() != 1) {
                log.info("WebSocket 用户验证失败：用户不存在或已停用");
                return false;
            }
            if (user.getRoleId() == null || user.getRoleId() != 0) {
                log.info("WebSocket 用户验证失败：仅管理员可建立监控连接");
                return false;
            }
            String tokenPv = JwtUtil.getPvFromToken(secret);
            String currentPv = JwtUtil.computePv(user);
            if (tokenPv == null || !tokenPv.equals(currentPv)) {
                log.info("WebSocket 用户验证失败：token 已失效");
                return false;
            }
            attributes.put("id", userId);
        }
        attributes.put("type", type);
        return true;
    }

    public String getClientIp(ServerHttpRequest request) {
        InetSocketAddress remoteAddress = request.getRemoteAddress();
        if (remoteAddress != null) {
            return remoteAddress.getAddress().getHostAddress();
        }
        return null;
    }


}
