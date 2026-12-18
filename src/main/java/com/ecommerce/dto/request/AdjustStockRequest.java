package com.ecommerce.dto.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AdjustStockRequest {

    @NotNull(message = "Stock delta is required")
    @Min(value = -1_000_000, message = "Stock delta must be at least -1,000,000")
    @Max(value = 1_000_000, message = "Stock delta must be at most 1,000,000")
    private Integer delta;
}
