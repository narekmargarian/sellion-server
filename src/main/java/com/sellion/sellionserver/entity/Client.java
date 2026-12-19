package com.sellion.sellionserver.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

@Entity
@Table(name = "clients")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class Client {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;
    private String address;
    private String ownerName;
    private String inn;
    private String phone;
    private String routeDay;
    private BigDecimal debt = BigDecimal.ZERO;
    private String managerId;
    private boolean isDeleted = false;
    private String bankAccount;
    private String bankName;
    private String category;
    private BigDecimal defaultPercent = BigDecimal.ZERO;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "client_category_discounts", joinColumns = @JoinColumn(name = "client_id"))
    @MapKeyColumn(name = "category_name")
    @Column(name = "discount_percent", precision = 10, scale = 2)
    private Map<String, BigDecimal> categoryDiscounts = new HashMap<>();

    public BigDecimal getDiscountForCategory(String productCategory) {
        if (productCategory != null && !productCategory.trim().isEmpty() && categoryDiscounts != null) {
            BigDecimal catDiscount = categoryDiscounts.get(productCategory.trim());
            if (catDiscount != null) {
                return catDiscount;
            }
        }
        return defaultPercent != null ? defaultPercent : BigDecimal.ZERO;
    }

}