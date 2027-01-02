package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.ecommerce.dto.response.OrderDetailResponseDto;
import com.ecommerce.dto.response.OrderResponseDto;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.exception.CartNotFoundException;
import com.ecommerce.exception.OrderNotFoundException;
import com.ecommerce.exception.ProductNotFoundException;
import com.ecommerce.mapper.OrderMapper;
import com.ecommerce.model.Cart;
import com.ecommerce.model.CartItem;
import com.ecommerce.model.Orders;
import com.ecommerce.model.Product;
import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.model.enums.OrderStatus;
import com.ecommerce.repository.CartItemRepository;
import com.ecommerce.repository.CartRepository;
import com.ecommerce.repository.InventoryRepository;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.service.impl.OrderServiceImpl;

@ExtendWith(MockitoExtension.class)
@DisplayName("OrderService Unit Tests")
class OrderServiceImplTest {

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private CartRepository cartRepository;

    @Mock
    private CartItemRepository cartItemRepository;

    @Mock
    private ProductRepository productRepository;

    @Mock
    private InventoryRepository inventoryRepository;

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private ProductCacheService productCacheService;

    @Mock
    private DomainOutboxService domainOutboxService;

    @InjectMocks
    private OrderServiceImpl orderService;

    private User sampleUser;
    private Cart sampleCart;
    private Product sampleProduct;
    private Orders sampleOrder;
    private OrderResponseDto sampleOrderSummaryDto;
    private OrderDetailResponseDto sampleOrderDetailDto;

    @BeforeEach
    void setUp() {
        sampleUser = User.builder()
                .id(1)
                .userName("john_doe")
                .email("john@example.com")
                .roles(new ArrayList<>())
                .build();

        sampleProduct = Product.builder()
                .id(100)
                .name("Mechanical Keyboard")
                .price(120.0)
                .build();

        sampleCart = Cart.builder()
                .id(5)
                .user(sampleUser)
                .cartItems(new ArrayList<>())
                .build();

        sampleOrder = Orders.builder()
                .id(50)
                .user(sampleUser)
                .orderDate(LocalDateTime.now())
                .status(OrderStatus.COMPLETED)
                .orderItems(new ArrayList<>())
                .build();

        sampleOrderSummaryDto = OrderResponseDto.builder()
                .orderId(50)
                .orderDate(LocalDateTime.now())
                .status("COMPLETED")
                .totalPrice(240.0)
                .build();

        sampleOrderDetailDto = OrderDetailResponseDto.builder()
                .orderId(50)
                .orderDate(LocalDateTime.now())
                .status("COMPLETED")
                .items(new ArrayList<>())
                .totalPrice(240.0)
                .build();
    }

    @Test
    @DisplayName("checkoutOrder: Should atomically deduct stock, create order, clear cart and return OrderResponseDto")
    void checkoutOrder_WhenSuccessful_ShouldDeductStockSnapshotPriceAndClearCart() {
        CartItem cartItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(2)
                .build();

        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findWithProductByCart(sampleCart)).thenReturn(List.of(cartItem));
        when(inventoryRepository.deductStock(100, 2)).thenReturn(1);
        when(orderRepository.save(any(Orders.class))).thenReturn(sampleOrder);
        when(orderMapper.toSummaryDTO(sampleOrder)).thenReturn(sampleOrderSummaryDto);

        OrderResponseDto result = orderService.checkoutOrder(sampleUser);

        assertNotNull(result);
        assertEquals(50, result.getOrderId());
        assertEquals("COMPLETED", result.getStatus());

        verify(inventoryRepository, times(1)).deductStock(100, 2);
        verify(orderRepository, times(1)).save(any(Orders.class));
        verify(cartItemRepository, times(1)).deleteByCart(sampleCart);
        verify(cartItemRepository, times(1)).flush();
        verify(productCacheService, times(1)).evictProductStocks(List.of(100));
        verify(productCacheService, never()).evictProductMeta(100);
        verify(domainOutboxService, times(1)).enqueue(
                org.mockito.ArgumentMatchers.eq("ORDER"),
                org.mockito.ArgumentMatchers.eq("50"),
                org.mockito.ArgumentMatchers.eq("OrderCompletedEvent"),
                org.mockito.ArgumentMatchers.eq("order.event.completed"),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                any()
        );
    }

    @Test
    @DisplayName("checkoutOrder: Should still succeed when Cache Redis eviction fails (Fail-Open)")
    void checkoutOrder_WhenCacheEvictionFails_ShouldStillSucceedFailOpen() {
        CartItem cartItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(2)
                .build();

        doThrow(new RuntimeException("Redis cache down"))
                .when(productCacheService).evictProductStocks(List.of(100));

        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findWithProductByCart(sampleCart)).thenReturn(List.of(cartItem));
        when(inventoryRepository.deductStock(100, 2)).thenReturn(1);
        when(orderRepository.save(any(Orders.class))).thenReturn(sampleOrder);
        when(orderMapper.toSummaryDTO(sampleOrder)).thenReturn(sampleOrderSummaryDto);

        OrderResponseDto result = orderService.checkoutOrder(sampleUser);

        assertNotNull(result);
        assertEquals(50, result.getOrderId());
        verify(productCacheService, times(1)).evictProductStocks(List.of(100));
    }

    @Test
    @DisplayName("checkoutOrder: Should deduct inventory in deterministic productId ASC order")
    void checkoutOrder_MultipleProducts_ShouldDeductInProductIdAscOrder() {
        Product productA = Product.builder().id(10).name("Product A").price(10.0).build();
        Product productB = Product.builder().id(20).name("Product B").price(20.0).build();
        CartItem itemB = CartItem.builder().id(2).cart(sampleCart).product(productB).quantity(1).build();
        CartItem itemA = CartItem.builder().id(1).cart(sampleCart).product(productA).quantity(3).build();

        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findWithProductByCart(sampleCart)).thenReturn(List.of(itemB, itemA));
        when(inventoryRepository.deductStock(10, 3)).thenReturn(1);
        when(inventoryRepository.deductStock(20, 1)).thenReturn(1);
        when(orderRepository.save(any(Orders.class))).thenReturn(sampleOrder);
        when(orderMapper.toSummaryDTO(sampleOrder)).thenReturn(sampleOrderSummaryDto);

        orderService.checkoutOrder(sampleUser);

        InOrder orderVerifier = inOrder(inventoryRepository);
        orderVerifier.verify(inventoryRepository).deductStock(10, 3);
        orderVerifier.verify(inventoryRepository).deductStock(20, 1);
    }

    @Test
    @DisplayName("checkoutOrder: Should throw CartNotFoundException when user has no cart")
    void checkoutOrder_WhenCartNotFound_ShouldThrowCartNotFoundException() {
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.empty());

        assertThrows(CartNotFoundException.class, () -> orderService.checkoutOrder(sampleUser));
        verify(orderRepository, never()).save(any(Orders.class));
    }

    @Test
    @DisplayName("checkoutOrder: Should throw BadRequestException when cart is empty")
    void checkoutOrder_WhenCartIsEmpty_ShouldThrowBadRequestException() {
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findWithProductByCart(sampleCart)).thenReturn(List.of());

        assertThrows(BadRequestException.class, () -> orderService.checkoutOrder(sampleUser));
        verify(orderRepository, never()).save(any(Orders.class));
    }

    @Test
    @DisplayName("checkoutOrder: Should throw BadRequestException when product stock is insufficient")
    void checkoutOrder_WhenStockInsufficientAtCheckout_ShouldThrowBadRequestException() {
        CartItem cartItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(5)
                .build();

        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findWithProductByCart(sampleCart)).thenReturn(List.of(cartItem));
        when(inventoryRepository.deductStock(100, 5)).thenReturn(0);
        when(productRepository.existsById(100)).thenReturn(true);
        when(inventoryRepository.existsById(100)).thenReturn(true);

        assertThrows(BadRequestException.class, () -> orderService.checkoutOrder(sampleUser));
        verify(orderRepository, never()).save(any(Orders.class));
    }

    @Test
    @DisplayName("checkoutOrder: Should throw ProductNotFoundException when product was concurrently deleted")
    void checkoutOrder_WhenProductDeletedConcurrently_ShouldThrowProductNotFoundException() {
        CartItem cartItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(1)
                .build();

        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findWithProductByCart(sampleCart)).thenReturn(List.of(cartItem));
        when(inventoryRepository.deductStock(100, 1)).thenReturn(0);
        when(productRepository.existsById(100)).thenReturn(false);

        assertThrows(ProductNotFoundException.class, () -> orderService.checkoutOrder(sampleUser));
        verify(orderRepository, never()).save(any(Orders.class));
    }

    @Test
    @DisplayName("checkoutOrder: Should throw IllegalStateException when product exists but inventory is missing")
    void checkoutOrder_WhenInventoryMissingForExistingProduct_ShouldThrowIllegalStateException() {
        CartItem cartItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(1)
                .build();

        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findWithProductByCart(sampleCart)).thenReturn(List.of(cartItem));
        when(inventoryRepository.deductStock(100, 1)).thenReturn(0);
        when(productRepository.existsById(100)).thenReturn(true);
        when(inventoryRepository.existsById(100)).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> orderService.checkoutOrder(sampleUser));
        verify(orderRepository, never()).save(any(Orders.class));
    }

    @Test
    @DisplayName("getOrderSummaries: Should return list of user order summaries")
    void getOrderSummaries_ShouldReturnListOfUserOrders() {
        List<Orders> ordersList = List.of(sampleOrder);
        List<OrderResponseDto> dtoList = List.of(sampleOrderSummaryDto);

        when(orderRepository.findByUserOrderByOrderDateDesc(sampleUser)).thenReturn(ordersList);
        when(orderMapper.toSummaryDTOs(ordersList)).thenReturn(dtoList);

        List<OrderResponseDto> result = orderService.getOrderSummaries(sampleUser);

        assertNotNull(result);
        assertEquals(1, result.size());
        assertEquals(50, result.get(0).getOrderId());
        verify(orderRepository, times(1)).findByUserOrderByOrderDateDesc(sampleUser);
    }

    @Test
    @DisplayName("getOrderDetail: Should return detail when requesting user is order owner")
    void getOrderDetail_WhenUserIsOwner_ShouldReturnDetailDto() {
        when(orderRepository.findById(50)).thenReturn(Optional.of(sampleOrder));
        when(orderMapper.toDetailDTO(sampleOrder)).thenReturn(sampleOrderDetailDto);

        OrderDetailResponseDto result = orderService.getOrderDetail(50, sampleUser);

        assertNotNull(result);
        assertEquals(50, result.getOrderId());
        verify(orderRepository, times(1)).findById(50);
    }

    @Test
    @DisplayName("getOrderDetail: Should return detail when requesting user is Admin")
    void getOrderDetail_WhenUserIsAdmin_ShouldReturnDetailDto() {
        User anotherUser = User.builder().id(2).userName("jane_doe").build();
        Orders anotherUserOrder = Orders.builder()
                .id(50)
                .user(anotherUser)
                .build();

        Role adminRole = Role.builder().name("ROLE_ADMIN").build();
        sampleUser.getRoles().add(adminRole);

        when(orderRepository.findById(50)).thenReturn(Optional.of(anotherUserOrder));
        when(orderMapper.toDetailDTO(anotherUserOrder)).thenReturn(sampleOrderDetailDto);

        OrderDetailResponseDto result = orderService.getOrderDetail(50, sampleUser);

        assertNotNull(result);
        verify(orderRepository, times(1)).findById(50);
    }

    @Test
    @DisplayName("getOrderDetail: Should throw BadRequestException when user is neither owner nor admin (Anti-IDOR)")
    void getOrderDetail_WhenUserIsNotOwnerAndNotAdmin_ShouldThrowBadRequestException() {
        User anotherUser = User.builder().id(2).userName("jane_doe").build();
        Orders anotherUserOrder = Orders.builder()
                .id(50)
                .user(anotherUser)
                .build();

        when(orderRepository.findById(50)).thenReturn(Optional.of(anotherUserOrder));

        assertThrows(BadRequestException.class, () -> orderService.getOrderDetail(50, sampleUser));
    }

    @Test
    @DisplayName("getOrderDetail: Should throw OrderNotFoundException when order does not exist")
    void getOrderDetail_WhenOrderNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(999)).thenReturn(Optional.empty());

        assertThrows(OrderNotFoundException.class, () -> orderService.getOrderDetail(999, sampleUser));
    }
}
