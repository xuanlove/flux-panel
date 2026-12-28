package com.admin.common.interceptor;


import com.admin.common.exception.UnauthorizedException;
import com.admin.common.utils.JwtUtil;
import com.admin.entity.User;
import com.admin.service.UserService;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.Objects;


/**
 * JWT拦截器，验证用户是否登录
 */
public class JwtInterceptor implements HandlerInterceptor {

    private final UserService userService;

    public JwtInterceptor(UserService userService) {
        this.userService = userService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String token = request.getHeader("Authorization");

        if (!StringUtils.hasText(token)) {
            throw new UnauthorizedException("未登录或token已过期");
        }

        if (!JwtUtil.validateToken(token)) {
            throw new UnauthorizedException("无效的token或token已过期");
        }

        Long userId;
        String tokenPv;
        try {
            userId = JwtUtil.getUserIdFromToken(token);
            tokenPv = JwtUtil.getPvFromToken(token);
        } catch (Exception e) {
            throw new UnauthorizedException("无效的token或token已过期");
        }

        User user = userService.getById(userId);
        if (user == null) {
            throw new UnauthorizedException("用户不存在或token已失效");
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            throw new UnauthorizedException("账户已停用");
        }
        // 密码、用户名、角色变更后旧 token 自动失效
        String currentPv = JwtUtil.computePv(user);
        if (tokenPv == null || !Objects.equals(tokenPv, currentPv)) {
            throw new UnauthorizedException("无效的token或token已过期");
        }

        return true;
    }
}
