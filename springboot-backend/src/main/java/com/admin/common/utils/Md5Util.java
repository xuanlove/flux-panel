package com.admin.common.utils;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * MD5工具类
 */
public class Md5Util {

    private static final String MD5_ALGORITHM = "MD5";
    private static final String DEFAULT_SALT = "admin_salt_2024";

    /** 密码哈希格式：pbkdf2$迭代次数$盐(Base64)$哈希(Base64) */
    private static final String PBKDF2_PREFIX = "pbkdf2";
    private static final String PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final int PBKDF2_ITERATIONS = 120000;
    private static final int PBKDF2_KEY_LENGTH = 256;
    private static final int PBKDF2_SALT_LENGTH = 16;

    /**
     * 使用 PBKDF2 + 随机盐对密码进行哈希（新密码统一使用该方式存储）
     *
     * @param password 原始密码
     * @return 形如 pbkdf2$120000$salt$hash 的哈希字符串
     */
    public static String hashPassword(String password) {
        if (password == null) {
            return null;
        }
        try {
            byte[] salt = new byte[PBKDF2_SALT_LENGTH];
            new SecureRandom().nextBytes(salt);
            byte[] hash = pbkdf2(password, salt, PBKDF2_ITERATIONS);
            return PBKDF2_PREFIX + "$" + PBKDF2_ITERATIONS + "$"
                    + Base64.getEncoder().encodeToString(salt) + "$"
                    + Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            throw new RuntimeException("密码加密失败", e);
        }
    }

    /**
     * 判断已存储的密码哈希是否为旧版无盐 MD5
     */
    public static boolean isLegacyHash(String storedPassword) {
        return storedPassword != null && !storedPassword.startsWith(PBKDF2_PREFIX + "$");
    }

    /**
     * 校验密码（兼容旧版无盐 MD5 与新版本 PBKDF2）
     *
     * @param password       原始密码
     * @param storedPassword 数据库中存储的密码哈希
     * @return 是否匹配
     */
    public static boolean verifyPassword(String password, String storedPassword) {
        if (password == null || storedPassword == null) {
            return false;
        }
        if (storedPassword.startsWith(PBKDF2_PREFIX + "$")) {
            try {
                String[] parts = storedPassword.split("\\$");
                if (parts.length != 4) {
                    return false;
                }
                int iterations = Integer.parseInt(parts[1]);
                byte[] salt = Base64.getDecoder().decode(parts[2]);
                byte[] expected = Base64.getDecoder().decode(parts[3]);
                byte[] actual = pbkdf2(password, salt, iterations);
                return MessageDigest.isEqual(expected, actual);
            } catch (Exception e) {
                return false;
            }
        }
        // 旧版无盐 MD5 兼容校验
        String encrypted = md5(password);
        return encrypted != null && encrypted.equalsIgnoreCase(storedPassword);
    }

    private static byte[] pbkdf2(String password, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, PBKDF2_KEY_LENGTH);
        SecretKeyFactory factory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM);
        return factory.generateSecret(spec).getEncoded();
    }
    
    /**
     * 基础MD5加密
     *
     * @param input 待加密字符串
     * @return MD5加密后的字符串（32位小写）
     */
    public static String md5(String input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        
        try {
            MessageDigest md = MessageDigest.getInstance(MD5_ALGORITHM);
            byte[] digest = md.digest(input.getBytes());
            return bytesToHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("MD5算法不可用", e);
        }
    }
    
    /**
     * MD5加密（使用默认盐值）
     *
     * @param input 待加密字符串
     * @return MD5加密后的字符串
     */
    public static String md5WithSalt(String input) {
        return md5WithSalt(input, DEFAULT_SALT);
    }
    
    /**
     * MD5加密（使用自定义盐值）
     *
     * @param input 待加密字符串
     * @param salt  盐值
     * @return MD5加密后的字符串
     */
    public static String md5WithSalt(String input, String salt) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        
        if (salt == null) {
            salt = DEFAULT_SALT;
        }
        
        return md5(input + salt);
    }
    
    /**
     * 生成随机盐值
     *
     * @param length 盐值长度
     * @return 随机盐值
     */
    public static String generateSalt(int length) {
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[length];
        random.nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt);
    }
    
    /**
     * 生成默认长度（16字节）的随机盐值
     *
     * @return 随机盐值
     */
    public static String generateSalt() {
        return generateSalt(16);
    }
    
    /**
     * 验证密码
     *
     * @param password    原始密码
     * @param hashedPassword 已加密的密码
     * @return 是否匹配
     */
    public static boolean verify(String password, String hashedPassword) {
        if (password == null || hashedPassword == null) {
            return false;
        }
        
        String encrypted = md5WithSalt(password);
        return encrypted.equals(hashedPassword);
    }
    
    /**
     * 验证密码（使用自定义盐值）
     *
     * @param password    原始密码
     * @param salt        盐值
     * @param hashedPassword 已加密的密码
     * @return 是否匹配
     */
    public static boolean verify(String password, String salt, String hashedPassword) {
        if (password == null || hashedPassword == null) {
            return false;
        }
        
        String encrypted = md5WithSalt(password, salt);
        return encrypted.equals(hashedPassword);
    }
    
    /**
     * 多次MD5加密
     *
     * @param input 待加密字符串
     * @param times 加密次数
     * @return 加密后的字符串
     */
    public static String md5Multiple(String input, int times) {
        if (input == null || input.isEmpty() || times <= 0) {
            return input;
        }
        
        String result = input;
        for (int i = 0; i < times; i++) {
            result = md5(result);
        }
        return result;
    }
    
    /**
     * 字节数组转十六进制字符串
     *
     * @param bytes 字节数组
     * @return 十六进制字符串
     */
    private static String bytesToHex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte b : bytes) {
            result.append(String.format("%02x", b));
        }
        return result.toString();
    }
    
    /**
     * 获取文件的MD5值
     *
     * @param bytes 文件字节数组
     * @return MD5值
     */
    public static String getFileMd5(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        
        try {
            MessageDigest md = MessageDigest.getInstance(MD5_ALGORITHM);
            byte[] digest = md.digest(bytes);
            return bytesToHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("MD5算法不可用", e);
        }
    }
}
