package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import com.ecommerce.dto.request.AdjustStockRequest;
import com.ecommerce.dto.request.ProductRequestDto;
import com.ecommerce.dto.response.ProductResponseDto;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.exception.ProductNotFoundException;
import com.ecommerce.mapper.ProductMapper;
import com.ecommerce.model.Inventory;
import com.ecommerce.model.Product;
import com.ecommerce.repository.InventoryRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.service.impl.ProductServiceImpl;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProductService Unit Tests")
class ProductServiceImplTest {

    @Mock
    private ProductRepository productRepository;

    @Mock
    private InventoryRepository inventoryRepository;

    @Mock
    private ProductMapper productMapper;

    @Mock
    private ProductCacheService productCacheService;

    @InjectMocks
    private ProductServiceImpl productService;

    private Product sampleProduct;
    private Inventory sampleInventory;
    private ProductResponseDto sampleResponseDto;
    private ProductRequestDto sampleRequestDto;

    @BeforeEach
    void setUp() {
        sampleProduct = Product.builder()
                .id(1)
                .name("MacBook Pro M3")
                .itemCode(1001)
                .price(2000.0)
                .version(0L)
                .build();

        sampleInventory = Inventory.builder()
                .productId(1)
                .product(sampleProduct)
                .stock(10)
                .build();

        sampleResponseDto = ProductResponseDto.builder()
                .id(1)
                .name("MacBook Pro M3")
                .itemCode(1001)
                .price(2000.0)
                .build();

        sampleRequestDto = ProductRequestDto.builder()
                .name("MacBook Pro M3")
                .itemCode(1001)
                .price(2000.0)
                .stock(10)
                .build();
    }

    @Test
    @DisplayName("getAllProducts: Should return list of ProductResponseDto with inventory stock")
    void getAllProducts_ShouldReturnListOfProductResponseDto() {
        List<Product> productList = List.of(sampleProduct);

        when(productRepository.findAll()).thenReturn(productList);
        when(inventoryRepository.findAllById(List.of(1))).thenReturn(List.of(sampleInventory));
        when(productMapper.toDTO(sampleProduct)).thenReturn(sampleResponseDto);

        List<ProductResponseDto> actual = productService.getAllProducts();

        assertNotNull(actual);
        assertEquals(1, actual.size());
        assertEquals("MacBook Pro M3", actual.get(0).getName());
        assertEquals(10, actual.get(0).getStock());
        verify(productRepository, times(1)).findAll();
        verify(inventoryRepository, times(1)).findAllById(List.of(1));
    }

    @Test
    @DisplayName("getAllProducts(Pageable): Should return paged ProductResponseDto with inventory stock")
    void getAllProducts_WithPageable_ShouldReturnPagedResponseDto() {
        Pageable pageable = PageRequest.of(0, 10);
        Page<Product> productPage = new PageImpl<>(List.of(sampleProduct), pageable, 1);

        when(productRepository.findAll(pageable)).thenReturn(productPage);
        when(inventoryRepository.findAllById(List.of(1))).thenReturn(List.of(sampleInventory));
        when(productMapper.toDTO(sampleProduct)).thenReturn(sampleResponseDto);

        Page<ProductResponseDto> actualPage = productService.getAllProducts(pageable);

        assertNotNull(actualPage);
        assertEquals(1, actualPage.getTotalElements());
        assertEquals(1, actualPage.getContent().size());
        assertEquals("MacBook Pro M3", actualPage.getContent().get(0).getName());
        assertEquals(10, actualPage.getContent().get(0).getStock());
        verify(productRepository, times(1)).findAll(pageable);
    }

    @Test
    @DisplayName("getProductById: Should delegate to ProductCacheService")
    void getProductById_WhenProductExists_ShouldReturnProductResponseDto() {
        ProductResponseDto cachedDto = ProductResponseDto.builder()
                .id(1)
                .name("MacBook Pro M3")
                .itemCode(1001)
                .price(2000.0)
                .stock(10)
                .build();
        when(productCacheService.getProductById(1)).thenReturn(cachedDto);

        ProductResponseDto actual = productService.getProductById(1);

        assertNotNull(actual);
        assertEquals(1, actual.getId());
        assertEquals("MacBook Pro M3", actual.getName());
        assertEquals(10, actual.getStock());
        verify(productCacheService, times(1)).getProductById(1);
        verify(productRepository, never()).findById(anyInt());
    }

    @Test
    @DisplayName("getProductById: Should propagate ProductNotFoundException from ProductCacheService")
    void getProductById_WhenProductNotFound_ShouldThrowProductNotFoundException() {
        when(productCacheService.getProductById(999))
                .thenThrow(new ProductNotFoundException("Product not found with id: 999"));

        assertThrows(ProductNotFoundException.class, () -> productService.getProductById(999));
        verify(productCacheService, times(1)).getProductById(999);
    }

    @Test
    @DisplayName("createProduct: Should save product and inventory when itemCode and name are unique")
    void createProduct_WhenItemCodeIsUnique_ShouldSaveAndReturnDto() {
        when(productRepository.existsByItemCode(1001)).thenReturn(false);
        when(productRepository.existsByName("MacBook Pro M3")).thenReturn(false);
        when(productMapper.toModel(sampleRequestDto)).thenReturn(sampleProduct);
        when(productRepository.saveAndFlush(sampleProduct)).thenReturn(sampleProduct);
        when(inventoryRepository.saveAndFlush(any(Inventory.class))).thenReturn(sampleInventory);
        when(productMapper.toDTO(sampleProduct)).thenReturn(sampleResponseDto);

        ProductResponseDto actual = productService.createProduct(sampleRequestDto);

        assertNotNull(actual);
        assertEquals(1001, actual.getItemCode());
        assertEquals(10, actual.getStock());
        verify(productRepository, times(1)).existsByItemCode(1001);
        verify(productRepository, times(1)).saveAndFlush(sampleProduct);
        verify(inventoryRepository, times(1)).saveAndFlush(any(Inventory.class));
        verify(productCacheService, times(1)).evictOnProductCreated(1);
    }

    @Test
    @DisplayName("createProduct: Should throw BadRequestException when itemCode already exists")
    void createProduct_WhenItemCodeAlreadyExists_ShouldThrowBadRequestException() {
        when(productRepository.existsByItemCode(1001)).thenReturn(true);

        assertThrows(BadRequestException.class, () -> productService.createProduct(sampleRequestDto));

        verify(productRepository, times(1)).existsByItemCode(1001);
        verify(productRepository, never()).saveAndFlush(any(Product.class));
    }

    @Test
    @DisplayName("updateProduct: Should update metadata and return DTO with current inventory stock")
    void updateProduct_WhenValid_ShouldUpdateAndReturnDto() {
        ProductRequestDto updateRequest = ProductRequestDto.builder()
                .name("MacBook Pro M3 Max")
                .itemCode(1001)
                .price(2500.0)
                .stock(15)
                .build();

        ProductResponseDto updatedDto = ProductResponseDto.builder()
                .id(1)
                .name("MacBook Pro M3 Max")
                .itemCode(1001)
                .price(2500.0)
                .build();

        when(productRepository.findById(1)).thenReturn(Optional.of(sampleProduct));
        when(productRepository.existsByName("MacBook Pro M3 Max")).thenReturn(false);
        when(productRepository.saveAndFlush(sampleProduct)).thenReturn(sampleProduct);
        when(inventoryRepository.findById(1)).thenReturn(Optional.of(sampleInventory));
        when(productMapper.toDTO(sampleProduct)).thenReturn(updatedDto);

        ProductResponseDto actual = productService.updateProduct(1, updateRequest);

        assertNotNull(actual);
        assertEquals("MacBook Pro M3 Max", actual.getName());
        assertEquals(2500.0, actual.getPrice());
        assertEquals(10, actual.getStock());
        verify(productMapper, times(1)).updateEntityFromDto(updateRequest, sampleProduct);
        verify(productRepository, times(1)).saveAndFlush(sampleProduct);
        verify(productCacheService, times(1)).evictProductMeta(1);
        verify(productCacheService, never()).evictProductStock(anyInt());
    }

    @Test
    @DisplayName("updateProduct: Should succeed fail-open when post-commit metadata cache eviction throws")
    void updateProduct_WhenCacheEvictionFails_ShouldStillSucceedFailOpen() {
        ProductRequestDto updateRequest = ProductRequestDto.builder()
                .name("MacBook Pro M3 FailOpen")
                .itemCode(1001)
                .price(2400.0)
                .stock(10)
                .build();
        when(productRepository.findById(1)).thenReturn(Optional.of(sampleProduct));
        when(productRepository.existsByName("MacBook Pro M3 FailOpen")).thenReturn(false);
        when(productRepository.saveAndFlush(sampleProduct)).thenReturn(sampleProduct);
        when(inventoryRepository.findById(1)).thenReturn(Optional.of(sampleInventory));
        when(productMapper.toDTO(sampleProduct)).thenReturn(sampleResponseDto);
        doThrow(new RuntimeException("Redis down")).when(productCacheService).evictProductMeta(1);

        ProductResponseDto actual = productService.updateProduct(1, updateRequest);

        assertNotNull(actual);
        verify(productCacheService, times(1)).evictProductMeta(1);
    }

    @Test
    @DisplayName("updateProduct: Should throw ProductNotFoundException when product does not exist")
    void updateProduct_WhenProductNotFound_ShouldThrowProductNotFoundException() {
        when(productRepository.findById(999)).thenReturn(Optional.empty());

        assertThrows(ProductNotFoundException.class, () -> productService.updateProduct(999, sampleRequestDto));
        verify(productRepository, never()).saveAndFlush(any(Product.class));
    }

    @Test
    @DisplayName("updateProduct: Should throw BadRequestException when changing to an existing itemCode")
    void updateProduct_WhenNewItemCodeAlreadyExists_ShouldThrowBadRequestException() {
        ProductRequestDto updateRequest = ProductRequestDto.builder()
                .name("MacBook Pro M3")
                .itemCode(2002)
                .price(2000.0)
                .stock(10)
                .build();

        when(productRepository.findById(1)).thenReturn(Optional.of(sampleProduct));
        when(productRepository.existsByItemCode(2002)).thenReturn(true);

        assertThrows(BadRequestException.class, () -> productService.updateProduct(1, updateRequest));
        verify(productRepository, never()).saveAndFlush(any(Product.class));
    }

    @Test
    @DisplayName("adjustStock: Should adjust stock atomically and read back with locking read")
    void adjustStock_WhenValid_ShouldAdjustAndReturnUpdatedStock() {
        AdjustStockRequest request = AdjustStockRequest.builder().delta(5).build();
        Inventory updatedInventory = Inventory.builder().productId(1).product(sampleProduct).stock(15).build();

        when(inventoryRepository.adjustStock(eq(1), eq(5), anyInt())).thenReturn(1);
        when(inventoryRepository.findByProductIdForUpdate(1)).thenReturn(Optional.of(updatedInventory));
        when(productRepository.findById(1)).thenReturn(Optional.of(sampleProduct));
        when(productMapper.toDTO(sampleProduct)).thenReturn(sampleResponseDto);

        ProductResponseDto actual = productService.adjustStock(1, request);

        assertNotNull(actual);
        assertEquals(15, actual.getStock());
        verify(inventoryRepository, times(1)).adjustStock(eq(1), eq(5), anyInt());
        verify(inventoryRepository, times(1)).findByProductIdForUpdate(1);
        verify(productCacheService, times(1)).evictProductStock(1);
        verify(productCacheService, never()).evictProductMeta(anyInt());
    }

    @Test
    @DisplayName("adjustStock: Should throw BadRequestException when delta is zero")
    void adjustStock_WhenDeltaIsZero_ShouldThrowBadRequestException() {
        AdjustStockRequest request = AdjustStockRequest.builder().delta(0).build();

        assertThrows(BadRequestException.class, () -> productService.adjustStock(1, request));
        verify(inventoryRepository, never()).adjustStock(anyInt(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("adjustStock: Should throw ProductNotFoundException when product does not exist")
    void adjustStock_WhenProductNotFound_ShouldThrowProductNotFoundException() {
        AdjustStockRequest request = AdjustStockRequest.builder().delta(5).build();
        when(inventoryRepository.adjustStock(eq(999), eq(5), anyInt())).thenReturn(0);
        when(productRepository.existsById(999)).thenReturn(false);

        assertThrows(ProductNotFoundException.class, () -> productService.adjustStock(999, request));
    }

    @Test
    @DisplayName("adjustStock: Should throw BadRequestException when negative delta exceeds stock")
    void adjustStock_WhenInsufficientStock_ShouldThrowBadRequestException() {
        AdjustStockRequest request = AdjustStockRequest.builder().delta(-50).build();
        when(inventoryRepository.adjustStock(eq(1), eq(-50), anyInt())).thenReturn(0);
        when(productRepository.existsById(1)).thenReturn(true);
        when(inventoryRepository.existsById(1)).thenReturn(true);

        assertThrows(BadRequestException.class, () -> productService.adjustStock(1, request));
    }

    @Test
    @DisplayName("deleteProduct: Should delete inventory first then product when product exists")
    void deleteProduct_WhenProductExists_ShouldDeleteInventoryThenProduct() {
        when(inventoryRepository.findByProductIdForUpdate(1)).thenReturn(Optional.of(sampleInventory));
        when(productRepository.findById(1)).thenReturn(Optional.of(sampleProduct));

        productService.deleteProduct(1);

        verify(inventoryRepository, times(1)).findByProductIdForUpdate(1);
        verify(inventoryRepository, times(1)).delete(sampleInventory);
        verify(inventoryRepository, times(1)).flush();
        verify(productRepository, times(1)).delete(sampleProduct);
        verify(productRepository, times(1)).flush();
        verify(productCacheService, times(1)).markProductDeleted(1);
    }

    @Test
    @DisplayName("deleteProduct: Should throw ProductNotFoundException when product does not exist")
    void deleteProduct_WhenProductNotFound_ShouldThrowProductNotFoundException() {
        when(inventoryRepository.findByProductIdForUpdate(999)).thenReturn(Optional.empty());
        when(productRepository.findById(999)).thenReturn(Optional.empty());

        assertThrows(ProductNotFoundException.class, () -> productService.deleteProduct(999));
        verify(productRepository, never()).delete(any(Product.class));
    }

    @Test
    @DisplayName("searchProducts: Should return paged ProductResponseDto matching search criteria")
    void searchProducts_ShouldReturnPagedResponseDto() {
        Pageable pageable = PageRequest.of(0, 10);
        Page<Product> matchingPage = new PageImpl<>(List.of(sampleProduct), pageable, 1);

        when(productRepository.findByNameContainingIgnoreCase("MacBook", pageable)).thenReturn(matchingPage);
        when(inventoryRepository.findAllById(List.of(1))).thenReturn(List.of(sampleInventory));
        when(productMapper.toDTO(sampleProduct)).thenReturn(sampleResponseDto);

        Page<ProductResponseDto> actualPage = productService.searchProducts("MacBook", pageable);

        assertNotNull(actualPage);
        assertFalse(actualPage.isEmpty());
        assertEquals(1, actualPage.getTotalElements());
        assertEquals("MacBook Pro M3", actualPage.getContent().get(0).getName());
        assertEquals(10, actualPage.getContent().get(0).getStock());
        verify(productRepository, times(1)).findByNameContainingIgnoreCase("MacBook", pageable);
    }
}
