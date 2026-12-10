package com.myshop.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "product_categories")
public class ProductCategory extends BaseEntity {

    @Column(nullable = false)
    private String name;

    @org.hibernate.annotations.Generated
    @Column(name = "category_no", insertable = false, updatable = false)
    @Setter(lombok.AccessLevel.NONE)
    private Long categoryNo;

    @Column(name = "parent_id")
    private java.util.UUID parentId;

    private int sortOrder = 0;

    private int isDeleted = 0;
}
