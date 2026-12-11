package com.fa26se040.icss.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;

/** V170 (G4 P1): khoảng hợp lệ và nhãn của một tham số AI Profile. editable = false: chỉ hiển thị (imgsz). */
@Entity
@Table(name = "ai_profile_param_specs")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AiProfileParamSpec {

    @Id
    @Column(name = "param_key", length = 60, nullable = false)
    private String paramKey;

    /** INTEGER | DECIMAL */
    @Column(name = "data_type", length = 20, nullable = false)
    private String dataType;

    @Column(name = "min_value", precision = 12, scale = 4)
    private BigDecimal minValue;

    @Column(name = "max_value", precision = 12, scale = 4)
    private BigDecimal maxValue;

    @Column(name = "unit", length = 20)
    private String unit;

    /** A = nhận diện danh tính, B = phát hiện người. */
    @Column(name = "group_code", length = 1, nullable = false)
    private String groupCode;

    @Column(name = "display_order", nullable = false)
    private Integer displayOrder;

    @Column(name = "label_vi", length = 150, nullable = false)
    private String labelVi;

    @Column(name = "tooltip_vi", columnDefinition = "TEXT")
    private String tooltipVi;

    @Column(name = "editable", nullable = false)
    private Boolean editable;
}
