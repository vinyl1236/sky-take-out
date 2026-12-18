package com.sky.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 配送范围校验结果
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DeliveryRangeVO implements Serializable {

    /** 拼接后的完整收货地址 */
    private String address;

    /** 配送距离（米），校验失败时可能为空 */
    private Double distance;

    /** 允许的配送范围（米） */
    private Integer range;

    /** 是否在配送范围内 */
    private Boolean inRange;

    /** 给前端弹窗用的提示语 */
    private String message;
}