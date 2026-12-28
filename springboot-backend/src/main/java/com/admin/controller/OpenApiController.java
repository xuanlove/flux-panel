package com.admin.controller;


import com.admin.common.aop.LogAnnotation;
import com.admin.common.lang.R;
import com.admin.common.utils.Md5Util;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletResponse;
import java.util.Map;

@RestController
@CrossOrigin
@RequestMapping("/api/v1/open_api")
public class OpenApiController extends BaseController {

    /**
     * 查询订阅用量。
     * 为避免密码出现在 URL / 访问日志中，改为 POST，凭据通过请求体或 X-User / X-Pwd 请求头传递。
     */
    @LogAnnotation
    @PostMapping("/sub_store")
    public Object create(
            @RequestBody(required = false) Map<String, String> body,
            @RequestHeader(value = "X-User", required = false) String headerUser,
            @RequestHeader(value = "X-Pwd", required = false) String headerPwd,
            @RequestParam(value = "tunnel", required = false, defaultValue = "-1") String tunnel,
            HttpServletResponse response) {
        String user = headerUser != null ? headerUser : (body != null ? body.get("user") : null);
        String pwd = headerPwd != null ? headerPwd : (body != null ? body.get("pwd") : null);
        if (body != null && body.get("tunnel") != null) {
            tunnel = body.get("tunnel");
        }

        if (user == null || user.isEmpty()) {
            return R.err("用户不能为空");
        }
        if (pwd == null || pwd.isEmpty()) {
            return R.err("密码不能为空");
        }

        User userInfo = userService.getOne(new QueryWrapper<User>().eq("user", user));
        if (userInfo == null) {
            return R.err("鉴权失败");
        }
        if (!Md5Util.verifyPassword(pwd, userInfo.getPwd())) {
            return R.err("鉴权失败");
        }

        final long GIGA = 1024L * 1024L * 1024L;
        String headerValue;

        if ("-1".equals(tunnel)) {
            headerValue = buildSubscriptionHeader(
                    nullToZero(userInfo.getInFlow()),
                    nullToZero(userInfo.getOutFlow()),
                    nullToZero(userInfo.getFlow()) * GIGA,
                    toExpireSeconds(userInfo.getExpTime())
            );
        } else {
            UserTunnel tunnelInfo = userTunnelService.getById(tunnel);
            if (tunnelInfo == null) {
                return R.err("隧道不存在");
            }
            if (!tunnelInfo.getUserId().toString().equals(userInfo.getId().toString())) {
                return R.err("隧道不存在");
            }
            headerValue = buildSubscriptionHeader(
                    nullToZero(tunnelInfo.getInFlow()),
                    nullToZero(tunnelInfo.getOutFlow()),
                    nullToZero(tunnelInfo.getFlow()) * GIGA,
                    toExpireSeconds(tunnelInfo.getExpTime())
            );
        }

        response.setHeader("subscription-userinfo", headerValue);
        return headerValue;
    }

    private long nullToZero(Long value) {
        return value == null ? 0L : value;
    }

    private long toExpireSeconds(Long expTime) {
        return expTime == null ? 0L : expTime / 1000;
    }

    private String buildSubscriptionHeader(long upload, long download, long total, long expire) {
        return String.format("upload=%d; download=%d; total=%d; expire=%d", upload, download, total, expire);
    }


}
