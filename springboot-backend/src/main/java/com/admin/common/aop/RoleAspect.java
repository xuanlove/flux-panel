package com.admin.common.aop;

import com.admin.common.annotation.RequireRole;
import com.admin.common.lang.R;
import com.admin.common.utils.JwtUtil;
import com.admin.entity.User;
import com.admin.service.UserService;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;

/**
 * 权限控制切面
 * 处理 @RequireRole 注解，检查管理员权限（role_id = 0）
 * 注意：JWT拦截器已经验证了token的有效性，这里从数据库读取最新角色与状态
 */
@Aspect
@Component
public class RoleAspect {

    @Resource
    private UserService userService;

    @Around("@annotation(requireRole)")
    public Object checkRole(ProceedingJoinPoint joinPoint, RequireRole requireRole) throws Throwable {
        // 获取当前请求
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return R.err(500, "无法获取请求信息");
        }

        HttpServletRequest request = attributes.getRequest();
        String token = request.getHeader("Authorization");
        if (token == null || token.isEmpty()) {
            return R.err(401, "未登录或token已过期");
        }

        Long userId;
        try {
            userId = JwtUtil.getUserIdFromToken(token);
        } catch (Exception e) {
            return R.err(401, "无法获取用户权限信息");
        }
        if (userId == null) {
            return R.err(401, "无法获取用户权限信息");
        }

        User user = userService.getById(userId);
        if (user == null) {
            return R.err(401, "用户不存在");
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            return R.err(403, "账号已停用");
        }
        // 检查是否为管理员（role_id = 0）
        if (user.getRoleId() == null || user.getRoleId() != 0) {
            return R.err(403, "权限不足，仅管理员可操作");
        }

        // 权限检查通过，执行原方法
        return joinPoint.proceed();
    }
}
