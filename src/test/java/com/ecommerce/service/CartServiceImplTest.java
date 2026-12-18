package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.ecommerce.dto.request.CartRequestDto;
import com.ecommerce.dto.response.CartResponseDto;
import com.ecommerce.exception.BadRequestException;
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
import com.ecommerce.service.impl.CartProvisioningService;
import com.ecommerce.service.impl.CartServiceImpl;

@ExtendWith(MockitoExtension.class)
@DisplayName("CartService Unit Tests")
class CartServiceImplTest {

    @Mock
    private CartRepository cartRepository;

    @Mock
    private CartItemRepository cartItemRepository;

    @Mock
    private ProductRepository productRepository;

    @Mock
    private InventoryRepository inventoryRepository;

    @Mock
    private CartProvisioningService cartProvisioningService;

    @Mock
    private CartMapper cartMapper;

    @InjectMocks
    private CartServiceImpl cartService;

    private User sampleUser;
    private Cart sampleCart;
    private Product sampleProduct;
    private Inventory sampleInventory;
    private CartResponseDto sampleCartResponseDto;

    @BeforeEach
    void setUp() {
        sampleUser = User.builder()
                .id(1)
                .userName("john_doe")
                .email("john@example.com")
                .build();

        sampleCart = Cart.builder()
                .id(10)
                .user(sampleUser)
                .cartItems(new ArrayList<>())
                .build();

        sampleProduct = Product.builder()
                .id(100)
                .name("Wireless Mouse")
                .price(25.0)
                .build();

        sampleInventory = Inventory.builder()
                .productId(100)
                .product(sampleProduct)
                .stock(5)
                .build();

        sampleCartResponseDto = CartResponseDto.builder()
                .cartItems(new ArrayList<>())
                .totalPrice(0.0)
                .build();
    }

    @Test
    @DisplayName("getCart: Should return CartResponseDto when cart exists for user")
    void getCart_WhenCartExists_ShouldReturnCartDto() {
        when(cartRepository.findByUser(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartMapper.toDTO(sampleCart)).thenReturn(sampleCartResponseDto);

        CartResponseDto result = cartService.getCart(sampleUser);

        assertNotNull(result);
        verify(cartRepository, times(1)).findByUser(sampleUser);
        verify(cartMapper, times(1)).toDTO(sampleCart);
    }

    @Test
    @DisplayName("getCart: Should provision and return new cart when user has no cart")
    void getCart_WhenCartDoesNotExist_ShouldCreateAndReturnNewCart() {
        when(cartRepository.findByUser(sampleUser)).thenReturn(Optional.empty());
        when(cartProvisioningService.createCart(sampleUser)).thenReturn(sampleCart);
        when(cartMapper.toDTO(sampleCart)).thenReturn(sampleCartResponseDto);

        CartResponseDto result = cartService.getCart(sampleUser);

        assertNotNull(result);
        verify(cartRepository, times(1)).findByUser(sampleUser);
        verify(cartProvisioningService, times(1)).createCart(sampleUser);
        verify(cartMapper, times(1)).toDTO(sampleCart);
    }

    @Test
    @DisplayName("addToCart: Should throw ProductNotFoundException when product does not exist")
    void addToCart_WhenProductNotFound_ShouldThrowProductNotFoundException() {
        CartRequestDto request = CartRequestDto.builder()
                .productId(999)
                .quantity(1)
                .build();

        when(cartRepository.existsByUser(sampleUser)).thenReturn(true);
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of());
        when(productRepository.findById(999)).thenReturn(Optional.empty());

        assertThrows(ProductNotFoundException.class, () -> cartService.addToCart(sampleUser, request));
        verify(cartItemRepository, never()).saveAndFlush(any(CartItem.class));
    }

    @Test
    @DisplayName("addToCart: Should add new item when product does not exist in cart")
    void addToCart_WhenProductNotInCart_ShouldAddNewItem() {
        CartRequestDto request = CartRequestDto.builder()
                .productId(100)
                .quantity(2)
                .build();

        when(cartRepository.existsByUser(sampleUser)).thenReturn(true);
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of());
        when(productRepository.findById(100)).thenReturn(Optional.of(sampleProduct));
        when(inventoryRepository.findById(100)).thenReturn(Optional.of(sampleInventory));
        when(cartItemRepository.saveAndFlush(any(CartItem.class))).thenAnswer(inv -> inv.getArgument(0));
        when(cartMapper.toDTO(anyList())).thenReturn(sampleCartResponseDto);

        CartResponseDto result = cartService.addToCart(sampleUser, request);

        assertNotNull(result);
        verify(cartItemRepository, times(1)).saveAndFlush(any(CartItem.class));
    }

    @Test
    @DisplayName("addToCart: Should increment quantity when product already exists in cart")
    void addToCart_WhenProductAlreadyInCart_ShouldIncrementQuantity() {
        CartItem existingItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(2)
                .build();

        CartRequestDto request = CartRequestDto.builder()
                .productId(100)
                .quantity(1)
                .build();

        when(cartRepository.existsByUser(sampleUser)).thenReturn(true);
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of(existingItem));
        when(productRepository.findById(100)).thenReturn(Optional.of(sampleProduct));
        when(inventoryRepository.findById(100)).thenReturn(Optional.of(sampleInventory));
        when(cartMapper.toDTO(anyList())).thenReturn(sampleCartResponseDto);

        CartResponseDto result = cartService.addToCart(sampleUser, request);

        assertNotNull(result);
        assertEquals(3, existingItem.getQuantity());
        verify(cartItemRepository, times(1)).saveAndFlush(existingItem);
    }

    @Test
    @DisplayName("addToCart: Should throw BadRequestException when total quantity exceeds available stock")
    void addToCart_WhenQuantityExceedsStock_ShouldThrowBadRequestException() {
        CartRequestDto request = CartRequestDto.builder()
                .productId(100)
                .quantity(6)
                .build();

        when(cartRepository.existsByUser(sampleUser)).thenReturn(true);
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of());
        when(productRepository.findById(100)).thenReturn(Optional.of(sampleProduct));
        when(inventoryRepository.findById(100)).thenReturn(Optional.of(sampleInventory));

        assertThrows(BadRequestException.class, () -> cartService.addToCart(sampleUser, request));
        verify(cartItemRepository, never()).saveAndFlush(any(CartItem.class));
    }

    @Test
    @DisplayName("updateCartItemQuantity: Should throw ProductNotFoundException when product is not in cart")
    void updateCartItemQuantity_WhenProductNotFoundInCart_ShouldThrowProductNotFoundException() {
        when(cartRepository.existsByUser(sampleUser)).thenReturn(true);
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of());

        assertThrows(ProductNotFoundException.class,
                () -> cartService.updateCartItemQuantity(sampleUser, 999, 2));
    }

    @Test
    @DisplayName("updateCartItemQuantity: Should update quantity when quantity is positive and in stock")
    void updateCartItemQuantity_WhenValidQuantity_ShouldUpdateQuantity() {
        CartItem existingItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(2)
                .build();

        when(cartRepository.existsByUser(sampleUser)).thenReturn(true);
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of(existingItem));
        when(inventoryRepository.findById(100)).thenReturn(Optional.of(sampleInventory));
        when(cartMapper.toDTO(anyList())).thenReturn(sampleCartResponseDto);

        CartResponseDto result = cartService.updateCartItemQuantity(sampleUser, 100, 4);

        assertNotNull(result);
        assertEquals(4, existingItem.getQuantity());
        verify(cartItemRepository, times(1)).saveAndFlush(existingItem);
    }

    @Test
    @DisplayName("updateCartItemQuantity: Should remove item from cart when quantity is zero or negative")
    void updateCartItemQuantity_WhenQuantityIsZeroOrNegative_ShouldRemoveItem() {
        CartItem existingItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(2)
                .build();

        when(cartRepository.existsByUser(sampleUser)).thenReturn(true);
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of(existingItem));
        when(cartMapper.toDTO(anyList())).thenReturn(sampleCartResponseDto);

        CartResponseDto result = cartService.updateCartItemQuantity(sampleUser, 100, 0);

        assertNotNull(result);
        verify(cartItemRepository, times(1)).delete(existingItem);
        verify(cartItemRepository, never()).saveAndFlush(existingItem);
    }

    @Test
    @DisplayName("updateCartItemQuantity: Should throw BadRequestException when quantity exceeds available stock")
    void updateCartItemQuantity_WhenQuantityExceedsStock_ShouldThrowBadRequestException() {
        CartItem existingItem = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(2)
                .build();

        when(cartRepository.existsByUser(sampleUser)).thenReturn(true);
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of(existingItem));
        when(inventoryRepository.findById(100)).thenReturn(Optional.of(sampleInventory));

        assertThrows(BadRequestException.class,
                () -> cartService.updateCartItemQuantity(sampleUser, 100, 10));

        assertEquals(2, existingItem.getQuantity());
        verify(cartItemRepository, never()).saveAndFlush(existingItem);
    }

    @Test
    @DisplayName("removeProductFromCart: Should throw ProductNotFoundException when product is not in cart")
    void removeProductFromCart_WhenProductNotInCart_ShouldThrowProductNotFoundException() {
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of());

        assertThrows(ProductNotFoundException.class,
                () -> cartService.removeProductFromCart(sampleUser, 999));
    }

    @Test
    @DisplayName("removeProductFromCart: Should remove item when product exists in cart")
    void removeProductFromCart_WhenProductExists_ShouldRemoveItem() {
        CartItem item = CartItem.builder()
                .id(1)
                .cart(sampleCart)
                .product(sampleProduct)
                .quantity(2)
                .build();

        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));
        when(cartItemRepository.findByCartForUpdate(sampleCart)).thenReturn(List.of(item));
        when(cartMapper.toDTO(anyList())).thenReturn(sampleCartResponseDto);

        CartResponseDto result = cartService.removeProductFromCart(sampleUser, 100);

        assertNotNull(result);
        verify(cartItemRepository, times(1)).delete(item);
        verify(cartItemRepository, times(1)).flush();
    }

    @Test
    @DisplayName("clearCart: Should remove all items from cart")
    void clearCart_ShouldEmptyAllItems() {
        when(cartRepository.findByUserForUpdate(sampleUser)).thenReturn(Optional.of(sampleCart));

        cartService.clearCart(sampleUser);

        verify(cartItemRepository, times(1)).deleteByCart(sampleCart);
        verify(cartItemRepository, times(1)).flush();
    }
}
