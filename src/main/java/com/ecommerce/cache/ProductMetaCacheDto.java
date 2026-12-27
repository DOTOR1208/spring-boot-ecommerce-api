package com.ecommerce.cache;

import com.ecommerce.dto.response.ProductResponseDto;
import com.ecommerce.model.Product;

/**
 * Immutable cached representation of product metadata (intentionally decoupled from volatile inventory stock).
 */
public record ProductMetaCacheDto(
        Integer id,
        String name,
        String description,
        Integer itemCode,
        String manufacturer,
        String category,
        Double price) {

    public static ProductMetaCacheDto fromEntity(final Product product) {
        return new ProductMetaCacheDto(
                product.getId(),
                product.getName(),
                product.getDescription(),
                product.getItemCode(),
                product.getManufacturer(),
                product.getCategory(),
                product.getPrice()
        );
    }

    public ProductResponseDto toResponseDto(final int stock) {
        return ProductResponseDto.builder()
                .id(this.id)
                .name(this.name)
                .description(this.description)
                .itemCode(this.itemCode)
                .manufacturer(this.manufacturer)
                .category(this.category)
                .stock(stock)
                .price(this.price)
                .build();
    }
}
