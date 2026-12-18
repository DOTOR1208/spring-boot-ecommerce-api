package com.ecommerce.service.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ecommerce.dto.request.CartRequestDto;
import com.ecommerce.dto.response.CartResponseDto;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.exception.CartNotFoundException;
import com.ecommerce.exception.ProductNotFoundException;
import com.ecommerce.mapper.CartMapper;
import com.ecommerce.model.Cart;
import com.ecommerce.model.CartItem;
import com.ecommerce.model.Inventory;
import com.ecommerce.model.Product;
import com.ecommerce.model.User;
import com.ecommerce.repository.CartItemRepository;
import com.ecommerce.repository.CartRepository;
import com.ecommerce.repository.InventoryRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.service.CartService;
import com.ecommerce.utils.DatabaseConstraintUtils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class CartServiceImpl implements CartService {

    private final CartRepository cartRepository;
    private final CartItemRepository cartItemRepository;
    private final ProductRepository productRepository;
    private final InventoryRepository inventoryRepository;
    private final CartProvisioningService cartProvisioningService;
    private final CartMapper cartMapper;

    @Override
    @Transactional
    public CartResponseDto getCart(final User user) {
        log.info("Fetching cart for user: '{}'", user.getUserName());
        Optional<Cart> existing = this.cartRepository.findByUser(user);
        if (existing.isPresent()) {
            return this.cartMapper.toDTO(existing.get());
        }

        try {
            log.info("No cart found for user '{}', provisioning a new cart", user.getUserName());
            Cart created = this.cartProvisioningService.createCart(user);
            return this.cartMapper.toDTO(created);
        } catch (DataIntegrityViolationException ex) {
            if (!DatabaseConstraintUtils.isUniqueConstraintViolation(ex)) {
                throw ex;
            }
            log.info("Concurrent cart provisioning detected for user '{}', reading existing cart", user.getUserName());
            Cart cart = this.cartRepository.findByUserForUpdate(user)
                    .orElseThrow(() -> new IllegalStateException(
                            "Cart provisioning failed for user: " + user.getUserName()));
            List<CartItem> items = this.cartItemRepository.findByCartForUpdate(cart);
            preloadProducts(items);
            return this.cartMapper.toDTO(items);
        }
    }

    @Override
    @Transactional
    public CartResponseDto addToCart(final User user, final CartRequestDto request) {
        log.info("Adding product ID {} (quantity: {}) to cart for user '{}'",
                request.getProductId(), request.getQuantity(), user.getUserName());

        Cart cart = getOrCreateCartForUpdate(user);
        List<CartItem> items = new ArrayList<>(this.cartItemRepository.findByCartForUpdate(cart));

        Product product = this.productRepository.findById(request.getProductId())
                .orElseThrow(() -> new ProductNotFoundException(
                        String.format("Product not found with id: %d", request.getProductId())));

        Optional<CartItem> existingItemOpt = items.stream()
                .filter(item -> item.getProduct() != null && item.getProduct().getId().equals(product.getId()))
                .findFirst();

        int requestedTotal = request.getQuantity();
        if (existingItemOpt.isPresent()) {
            requestedTotal += existingItemOpt.get().getQuantity();
        }

        int availableStock = this.inventoryRepository.findById(product.getId())
                .map(Inventory::getStock)
                .orElse(0);

        if (availableStock < requestedTotal) {
            log.warn("Insufficient stock for product ID {}. Available: {}, Requested: {}",
                    product.getId(), availableStock, requestedTotal);
            throw new BadRequestException(
                    String.format("Insufficient stock for product '%s'. Available: %d, Requested: %d",
                            product.getName(), availableStock, requestedTotal));
        }

        if (existingItemOpt.isPresent()) {
            CartItem existingItem = existingItemOpt.get();
            existingItem.setQuantity(existingItem.getQuantity() + request.getQuantity());
            this.cartItemRepository.saveAndFlush(existingItem);
            log.info("Updated quantity for product ID {} to {} in cart ID {}",
                    product.getId(), existingItem.getQuantity(), cart.getId());
        } else {
            CartItem newItem = CartItem.builder()
                    .cart(cart)
                    .product(product)
                    .quantity(request.getQuantity())
                    .build();
            CartItem savedItem = this.cartItemRepository.saveAndFlush(newItem);
            items.add(savedItem);
            log.info("Added new product ID {} with quantity {} to cart ID {}",
                    product.getId(), request.getQuantity(), cart.getId());
        }

        preloadProducts(items);
        return this.cartMapper.toDTO(items);
    }

    @Override
    @Transactional
    public CartResponseDto removeProductFromCart(final User user, final Integer productId) {
        log.info("Removing product ID {} from cart for user '{}'", productId, user.getUserName());

        Cart cart = this.cartRepository.findByUserForUpdate(user)
                .orElseThrow(() -> new CartNotFoundException("Cart not found for user"));

        List<CartItem> items = new ArrayList<>(this.cartItemRepository.findByCartForUpdate(cart));

        CartItem itemToRemove = items.stream()
                .filter(item -> item.getProduct() != null && item.getProduct().getId().equals(productId))
                .findFirst()
                .orElseThrow(() -> new ProductNotFoundException(
                        String.format("Product with id %d not found in cart", productId)));

        this.cartItemRepository.delete(itemToRemove);
        this.cartItemRepository.flush();
        items.remove(itemToRemove);
        log.info("Product ID {} removed from cart ID {}", productId, cart.getId());

        preloadProducts(items);
        return this.cartMapper.toDTO(items);
    }

    @Override
    @Transactional
    public CartResponseDto updateCartItemQuantity(final User user, final Integer productId, final Integer quantity) {
        log.info("Updating quantity of product ID {} to {} in cart for user '{}'",
                productId, quantity, user.getUserName());

        Cart cart = getOrCreateCartForUpdate(user);
        List<CartItem> items = new ArrayList<>(this.cartItemRepository.findByCartForUpdate(cart));

        CartItem existingItem = items.stream()
                .filter(item -> item.getProduct() != null && item.getProduct().getId().equals(productId))
                .findFirst()
                .orElseThrow(() -> new ProductNotFoundException(
                        String.format("Product with id %d not found in cart", productId)));

        if (quantity <= 0) {
            log.info("Quantity is <= 0 ({}), removing product ID {} from cart ID {}",
                    quantity, productId, cart.getId());
            this.cartItemRepository.delete(existingItem);
            this.cartItemRepository.flush();
            items.remove(existingItem);
        } else {
            Product product = existingItem.getProduct();
            int availableStock = this.inventoryRepository.findById(product.getId())
                    .map(Inventory::getStock)
                    .orElse(0);
            if (availableStock < quantity) {
                log.warn("Insufficient stock for product ID {}. Available: {}, Requested: {}",
                        product.getId(), availableStock, quantity);
                throw new BadRequestException(
                        String.format("Insufficient stock for product '%s'. Available: %d, Requested: %d",
                                product.getName(), availableStock, quantity));
            }
            existingItem.setQuantity(quantity);
            this.cartItemRepository.saveAndFlush(existingItem);
            log.info("Updated quantity of product ID {} to {} in cart ID {}", productId, quantity, cart.getId());
        }

        preloadProducts(items);
        return this.cartMapper.toDTO(items);
    }

    @Override
    @Transactional
    public void clearCart(final User user) {
        log.info("Clearing cart for user '{}'", user.getUserName());

        Cart cart = this.cartRepository.findByUserForUpdate(user)
                .orElseThrow(() -> new CartNotFoundException("Cart not found for user"));

        this.cartItemRepository.deleteByCart(cart);
        this.cartItemRepository.flush();
        log.info("Cart cleared successfully for user '{}'", user.getUserName());
    }

    /**
     * Avoids InnoDB gap-lock self-deadlock with REQUIRES_NEW provisioning:
     * 1. Non-locking existsByUser check (no gap lock, no L1 cache entity)
     * 2. Provision via REQUIRES_NEW if absent, catching unique violation outside the proxy
     * 3. Acquire PESSIMISTIC_WRITE current-read lock on the now-existing Cart row
     */
    private Cart getOrCreateCartForUpdate(final User user) {
        if (!this.cartRepository.existsByUser(user)) {
            try {
                this.cartProvisioningService.createCart(user);
            } catch (DataIntegrityViolationException ex) {
                if (!DatabaseConstraintUtils.isUniqueConstraintViolation(ex)) {
                    throw ex;
                }
            }
        }
        return this.cartRepository.findByUserForUpdate(user)
                .orElseThrow(() -> new IllegalStateException(
                        "Cart provisioning failed for user: " + user.getUserName()));
    }

    private void preloadProducts(final List<CartItem> items) {
        if (items.isEmpty()) {
            return;
        }
        List<Integer> productIds = items.stream()
                .map(CartItem::getProduct)
                .filter(p -> p != null && p.getId() != null)
                .map(Product::getId)
                .distinct()
                .toList();
        if (!productIds.isEmpty()) {
            this.productRepository.findAllById(productIds);
        }
    }
}
