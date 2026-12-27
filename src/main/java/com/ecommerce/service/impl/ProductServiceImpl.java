package com.ecommerce.service.impl;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
import com.ecommerce.service.ProductCacheService;
import com.ecommerce.service.ProductService;
import com.ecommerce.utils.DatabaseConstraintUtils;
import com.ecommerce.utils.TransactionUtils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProductServiceImpl implements ProductService {

    static final int MAX_STOCK = 100_000_000;

    private final ProductRepository productRepository;
    private final InventoryRepository inventoryRepository;
    private final ProductMapper productMapper;
    private final ProductCacheService productCacheService;

    @Override
    @Transactional(readOnly = true)
    public List<ProductResponseDto> getAllProducts() {
        log.info("Fetching all products");
        List<Product> products = this.productRepository.findAll();
        return toDtosWithStock(products);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ProductResponseDto> getAllProducts(final Pageable pageable) {
        log.info("Fetching products with pagination: {}", pageable);
        Page<Product> page = this.productRepository.findAll(pageable);
        Map<Integer, Integer> stockMap = loadStockMap(page.getContent());
        return page.map(product -> toDtoWithStock(product, stockMap.getOrDefault(product.getId(), 0)));
    }

    @Override
    public ProductResponseDto getProductById(final Integer id) {
        log.info("Fetching product by ID: {}", id);
        return this.productCacheService.getProductById(id);
    }

    @Override
    @Transactional
    public ProductResponseDto createProduct(final ProductRequestDto request) {
        log.info("Creating product with name: '{}', itemCode: {}", request.getName(), request.getItemCode());

        if (this.productRepository.existsByItemCode(request.getItemCode())) {
            log.warn("Create product failed: itemCode {} already exists", request.getItemCode());
            throw new BadRequestException(String.format("Product with itemCode '%d' already exists", request.getItemCode()));
        }

        if (this.productRepository.existsByName(request.getName())) {
            log.warn("Create product failed: name '{}' already exists", request.getName());
            throw new BadRequestException(String.format("Product with name '%s' already exists", request.getName()));
        }

        int initialStock = request.getStock() != null ? request.getStock() : 0;
        if (initialStock > MAX_STOCK) {
            throw new BadRequestException(String.format("Initial stock exceeds maximum allowed limit: %d", MAX_STOCK));
        }

        Product product = this.productMapper.toModel(request);
        Product savedProduct;
        try {
            savedProduct = this.productRepository.saveAndFlush(product);
        } catch (DataIntegrityViolationException ex) {
            if (DatabaseConstraintUtils.isUniqueConstraintViolation(ex)) {
                log.warn("Concurrent create product conflict for name '{}' or itemCode {}",
                        request.getName(), request.getItemCode());
                throw new BadRequestException("Product with the same name or itemCode already exists");
            }
            throw ex;
        }

        Inventory inventory = Inventory.builder()
                .product(savedProduct)
                .stock(initialStock)
                .build();
        Inventory savedInventory = this.inventoryRepository.saveAndFlush(inventory);
        Integer savedProductId = savedProduct.getId();
        runCacheSyncAfterCommit(
                () -> this.productCacheService.evictOnProductCreated(savedProductId),
                "evictOnProductCreated productId=" + savedProductId
        );

        log.info("Product created successfully with ID: {}, initial stock: {}",
                savedProductId, savedInventory.getStock());
        return toDtoWithStock(savedProduct, savedInventory.getStock());
    }

    @Override
    @Transactional
    public ProductResponseDto updateProduct(final Integer id, final ProductRequestDto request) {
        log.info("Updating product metadata with ID: {}", id);

        Product product = this.productRepository.findById(id)
                .orElseThrow(() -> new ProductNotFoundException(String.format("Product not found with id: %d", id)));

        if (request.getItemCode() != null
                && !product.getItemCode().equals(request.getItemCode())
                && this.productRepository.existsByItemCode(request.getItemCode())) {
            log.warn("Update product failed: itemCode {} already exists", request.getItemCode());
            throw new BadRequestException(String.format("Product with itemCode '%d' already exists", request.getItemCode()));
        }

        if (request.getName() != null
                && !product.getName().equals(request.getName())
                && this.productRepository.existsByName(request.getName())) {
            log.warn("Update product failed: name '{}' already exists", request.getName());
            throw new BadRequestException(String.format("Product with name '%s' already exists", request.getName()));
        }

        this.productMapper.updateEntityFromDto(request, product);

        Product updatedProduct;
        try {
            updatedProduct = this.productRepository.saveAndFlush(product);
        } catch (DataIntegrityViolationException ex) {
            if (DatabaseConstraintUtils.isUniqueConstraintViolation(ex)) {
                log.warn("Concurrent update product conflict for name '{}' or itemCode {}",
                        request.getName(), request.getItemCode());
                throw new BadRequestException("Product with the same name or itemCode already exists");
            }
            throw ex;
        }

        int currentStock = this.inventoryRepository.findById(id)
                .map(Inventory::getStock)
                .orElse(0);
        runCacheSyncAfterCommit(
                () -> this.productCacheService.evictProductMeta(id),
                "evictProductMeta productId=" + id
        );
        log.info("Product metadata with ID: {} updated successfully", id);
        return toDtoWithStock(updatedProduct, currentStock);
    }

    @Override
    @Transactional
    public ProductResponseDto adjustStock(final Integer id, final AdjustStockRequest request) {
        int delta = request.getDelta();
        if (delta == 0) {
            throw new BadRequestException("Stock adjustment delta must not be zero");
        }

        log.info("Adjusting stock for product ID: {} by delta: {}", id, delta);
        int updatedRows = this.inventoryRepository.adjustStock(id, delta, MAX_STOCK);

        if (updatedRows == 0) {
            if (!this.productRepository.existsById(id)) {
                throw new ProductNotFoundException(String.format("Product not found with id: %d", id));
            }
            if (!this.inventoryRepository.existsById(id)) {
                throw new IllegalStateException(String.format("Inventory record missing for product id: %d", id));
            }
            if (delta > 0) {
                throw new BadRequestException(
                        String.format("Stock adjustment would exceed maximum allowed limit: %d", MAX_STOCK));
            }
            throw new BadRequestException(
                    String.format("Insufficient stock for adjustment of %d on product id: %d", delta, id));
        }

        Inventory lockedInventory = this.inventoryRepository.findByProductIdForUpdate(id)
                .orElseThrow(() -> new IllegalStateException(
                        String.format("Inventory record missing for product id: %d", id)));
        Product product = this.productRepository.findById(id)
                .orElseThrow(() -> new ProductNotFoundException(String.format("Product not found with id: %d", id)));

        runCacheSyncAfterCommit(
                () -> this.productCacheService.evictProductStock(id),
                "evictProductStock productId=" + id
        );
        log.info("Stock for product ID: {} adjusted by {}. New stock: {}", id, delta, lockedInventory.getStock());
        return toDtoWithStock(product, lockedInventory.getStock());
    }

    @Override
    @Transactional
    public void deleteProduct(final Integer id) {
        log.info("Deleting product with ID: {}", id);

        Inventory inventory = this.inventoryRepository.findByProductIdForUpdate(id)
                .orElse(null);

        Product product = this.productRepository.findById(id)
                .orElseThrow(() -> new ProductNotFoundException(String.format("Product not found with id: %d", id)));

        if (inventory != null) {
            this.inventoryRepository.delete(inventory);
            this.inventoryRepository.flush();
        }

        try {
            this.productRepository.delete(product);
            this.productRepository.flush();
        } catch (DataIntegrityViolationException ex) {
            log.warn("Delete product ID {} blocked by database integrity constraint (e.g. referenced by orders)", id);
            throw new BadRequestException("Cannot delete product because it is referenced by existing orders");
        }

        runCacheSyncAfterCommit(
                () -> this.productCacheService.markProductDeleted(id),
                "markProductDeleted productId=" + id
        );
        log.info("Product with ID: {} deleted successfully", id);
    }

    private void runCacheSyncAfterCommit(final Runnable action, final String operation) {
        if (this.productCacheService == null) {
            return;
        }
        TransactionUtils.afterCommit(() -> {
            try {
                action.run();
            } catch (RuntimeException ex) {
                log.warn("Post-commit product cache sync failed (fail-open) [{}]: {}", operation, ex.getMessage());
            }
        });
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ProductResponseDto> searchProducts(final String name, final Pageable pageable) {
        log.info("Searching products by name '{}' with pagination: {}", name, pageable);
        Page<Product> page = this.productRepository.findByNameContainingIgnoreCase(name, pageable);
        Map<Integer, Integer> stockMap = loadStockMap(page.getContent());
        return page.map(product -> toDtoWithStock(product, stockMap.getOrDefault(product.getId(), 0)));
    }

    private List<ProductResponseDto> toDtosWithStock(final List<Product> products) {
        if (products.isEmpty()) {
            return List.of();
        }
        Map<Integer, Integer> stockMap = loadStockMap(products);
        return products.stream()
                .map(product -> toDtoWithStock(product, stockMap.getOrDefault(product.getId(), 0)))
                .toList();
    }

    private Map<Integer, Integer> loadStockMap(final List<Product> products) {
        if (products.isEmpty()) {
            return Map.of();
        }
        List<Integer> productIds = products.stream()
                .map(Product::getId)
                .toList();
        return this.inventoryRepository.findAllById(productIds).stream()
                .collect(Collectors.toMap(Inventory::getProductId, Inventory::getStock));
    }

    private ProductResponseDto toDtoWithStock(final Product product, final Integer stock) {
        ProductResponseDto dto = this.productMapper.toDTO(product);
        dto.setStock(stock);
        return dto;
    }
}
