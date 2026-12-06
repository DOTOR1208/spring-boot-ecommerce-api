package com.ecommerce.dto.response;

import java.util.Date;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SignInResponse {

    private String token;
    private Date expiredDate;
    private String refreshToken;
    private Date refreshExpiredDate;
}
