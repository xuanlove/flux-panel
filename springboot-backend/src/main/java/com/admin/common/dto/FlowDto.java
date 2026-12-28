package com.admin.common.dto;


import lombok.Data;

@Data
public class FlowDto {
    // 转发id_类型
    private String n;

    // 下载流量（节点 outputBytes，累加到 out_flow）
    private Long u;

    // 上传流量（节点 inputBytes，累加到 in_flow）
    private Long d;
}
