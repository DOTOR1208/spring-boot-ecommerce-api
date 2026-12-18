package com.ecommerce.service.impl;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ecommerce.model.Cart;
import com.ecommerce.model.User;
import com.ecommerce.repository.CartRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class CartProvisioningService {

    private final CartRepository cartRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Cart createCart(final User user) {
        Cart newCart = Cart.builder()
                .user(user)
                .build();
        return this.cartRepository.saveAndFlush(newCart);
    }
}
