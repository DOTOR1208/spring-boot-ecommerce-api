package com.ecommerce.service.impl;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ecommerce.dto.response.OrderDetailResponseDto;
import com.ecommerce.dto.response.OrderResponseDto;
import com.ecommerce.eda.EdaRoutingKeys;
import com.ecommerce.eda.OrderCompletedPayload;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.exception.CartNotFoundException;
import com.ecommerce.exception.OrderNotFoundException;
import com.ecommerce.exception.ProductNotFoundException;
import com.ecommerce.mapper.OrderMapper;
import com.ecommerce.model.Cart;
import com.ecommerce.model.CartItem;
import com.ecommerce.model.OrderItem;
import com.ecommerce.model.Orders;
import com.ecommerce.model.Product;
import com.ecommerce.model.User;
import com.ecommerce.model.enums.OrderStatus;
import com.ecommerce.repository.CartItemRepository;
import com.ecommerce.repository.CartRepository;
import com.ecommerce.repository.InventoryRepository;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.service.DomainOutboxService;
import com.ecommerce.service.OrderService;
import com.ecommerce.service.ProductCacheService;
import com.ecommerce.utils.TransactionUtils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {

    private final OrderRepository orderRepository;
    private final CartRepository cartRepository;
    private final CartItemRepository cartItemRepository;
    private final ProductRepository productRepository;
    private final InventoryRepository inventoryRepository;
    private final OrderMapper orderMapper;
    private final ProductCacheService productCacheService;
    private final DomainOutboxService domainOutboxService;

    @Override
    @Transactional
    public OrderResponseDto checkoutOrder(final User user) {
        log.info("Processing checkout for user: '{}'", user.getUserName());

        Cart cart = this.cartRepository.findByUserForUpdate(user)
                .orElseThrow(() -> new CartNotFoundException("Cart not found for user"));

        List<CartItem> cartItems = this.cartItemRepository.findWithProductByCart(cart);
        if (cartItems == null || cartItems.isEmpty()) {
            log.warn("Checkout rejected: cart is empty for user '{}'", user.getUserName());
            throw new BadRequestException("Cart is empty. Please add products to cart before checkout.");
        }

        for (CartItem item : cartItems) {
            if (item.getProduct() == null || item.getProduct().getId() == null) {
                throw new BadRequestException("Cart contains an invalid product item");
            }
        }

        // Acquire Inventory row locks in deterministic productId ASC order to reduce deadlock risk
        List<CartItem> sortedItems = cartItems.stream()
                .sorted(Comparator.comparing(item -> item.getProduct().getId()))
                .toList();

        for (CartItem item : sortedItems) {
            Product product = item.getProduct();
            int updatedRows = this.inventoryRepository.deductStock(product.getId(), item.getQuantity());
            if (updatedRows == 0) {
                if (!this.productRepository.existsById(product.getId())) {
                    log.warn("Checkout failed: product ID {} was deleted concurrently", product.getId());
                    throw new ProductNotFoundException(
                            String.format("Product not found with id: %d", product.getId()));
                }
                if (!this.inventoryRepository.existsById(product.getId())) {
                    log.error("Checkout failed: inventory record missing for existing product ID {}", product.getId());
                    throw new IllegalStateException(
                            String.format("Inventory record missing for product id: %d", product.getId()));
                }
                log.warn("Checkout failed: insufficient stock for product '{}'. Requested: {}",
                        product.getName(), item.getQuantity());
                throw new BadRequestException(
                        String.format("Insufficient stock for product '%s'. Requested: %d",
                                product.getName(), item.getQuantity()));
            }
        }

        Orders order = Orders.builder()
                .user(user)
                .orderDate(LocalDateTime.now())
                .status(OrderStatus.COMPLETED)
                .build();

        List<OrderItem> orderItems = sortedItems.stream().map(cartItem ->
                OrderItem.builder()
                        .order(order)
                        .product(cartItem.getProduct())
                        .quantity(cartItem.getQuantity())
                        .priceAtOrderTime(cartItem.getProduct().getPrice())
                        .build()
        ).toList();

        order.setOrderItems(orderItems);
        Orders savedOrder = this.orderRepository.save(order);

        this.cartItemRepository.deleteByCart(cart);
        this.cartItemRepository.flush();

        enqueueOrderCompletedEvent(savedOrder, user, orderItems);
        evictProductCaches(orderItems);

        log.info("Checkout completed successfully for user '{}'. Order ID: {}", user.getUserName(), savedOrder.getId());
        return this.orderMapper.toSummaryDTO(savedOrder);
    }

    private void enqueueOrderCompletedEvent(
            final Orders savedOrder,
            final User user,
            final List<OrderItem> orderItems) {
        if (this.domainOutboxService == null || savedOrder == null || savedOrder.getId() == null) {
            return;
        }
        int totalQuantity = orderItems.stream().mapToInt(OrderItem::getQuantity).sum();
        double totalAmount = orderItems.stream()
                .mapToDouble(item -> item.getPriceAtOrderTime() * item.getQuantity())
                .sum();

        OrderCompletedPayload payload = new OrderCompletedPayload(
                savedOrder.getId(),
                user.getId(),
                user.getUserName(),
                totalQuantity,
                totalAmount,
                Instant.now()
        );

        this.domainOutboxService.enqueue(
                "ORDER",
                String.valueOf(savedOrder.getId()),
                EdaRoutingKeys.ORDER_COMPLETED_EVENT_TYPE,
                EdaRoutingKeys.ORDER_COMPLETED_ROUTING_KEY,
                null,
                null,
                payload
        );
    }

    private void evictProductCaches(final List<OrderItem> orderItems) {
        if (this.productCacheService == null || orderItems == null || orderItems.isEmpty()) {
            return;
        }
        List<Integer> productIds = orderItems.stream()
                .map(item -> item.getProduct().getId())
                .distinct()
                .toList();

        TransactionUtils.afterCommit(() -> {
            try {
                this.productCacheService.evictProductStocks(productIds);
            } catch (RuntimeException ex) {
                log.warn("Cache Redis stock eviction after checkout failed (fail-open) for productIds={}: {}",
                        productIds, ex.getMessage());
            }
        });
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderResponseDto> getOrderSummaries(final User user) {
        log.info("Fetching order summaries for user: '{}'", user.getUserName());
        List<Orders> orders = this.orderRepository.findByUserOrderByOrderDateDesc(user);
        return this.orderMapper.toSummaryDTOs(orders);
    }

    @Override
    @Transactional(readOnly = true)
    public OrderDetailResponseDto getOrderDetail(final Integer orderId, final User user) {
        log.info("Fetching order detail for order ID {} and user '{}'", orderId, user.getUserName());

        Orders order = this.orderRepository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(String.format("Order not found with id: %d", orderId)));

        boolean isOwner = order.getUser() != null && order.getUser().getId().equals(user.getId());
        boolean isAdmin = user.getRoles() != null && user.getRoles().stream()
                .anyMatch(r -> "ADMIN".equalsIgnoreCase(r.getName()) || "ROLE_ADMIN".equalsIgnoreCase(r.getName()));

        if (!isOwner && !isAdmin) {
            log.warn("Access denied to order ID {} for user '{}'", orderId, user.getUserName());
            throw new BadRequestException("You do not have permission to view this order");
        }

        return this.orderMapper.toDetailDTO(order);
    }
}
