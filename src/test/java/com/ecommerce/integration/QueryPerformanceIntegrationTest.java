package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;

import com.ecommerce.dto.response.OrderDetailResponseDto;
import com.ecommerce.dto.response.OrderResponseDto;
import com.ecommerce.dto.response.UserResponseDto;
import com.ecommerce.model.OrderItem;
import com.ecommerce.model.Orders;
import com.ecommerce.model.Product;
import com.ecommerce.model.User;
import com.ecommerce.model.enums.OrderStatus;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.service.OrderService;
import com.ecommerce.service.UserService;

import jakarta.persistence.EntityManagerFactory;

@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@DisplayName("N+1 Query Elimination & Batch Fetch Integration Tests")
class QueryPerformanceIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderService orderService;

    @Autowired
    private UserService userService;

    @Test
    @DisplayName("OrderService.getOrderSummaries & getOrderDetail execute constant queries without N+1")
    void orderQueries_MultipleOrdersWithItems_AvoidNPlusOne() {
        createUserAndGetToken("nplus1_order_user");
        User user = userRepository.findByUserName("nplus1_order_user").orElseThrow();

        Product p1 = productRepository.save(Product.builder()
                .name("NPlus1 Product A")
                .itemCode(9901)
                .stock(100)
                .price(10.0)
                .build());
        Product p2 = productRepository.save(Product.builder()
                .name("NPlus1 Product B")
                .itemCode(9902)
                .stock(100)
                .price(20.0)
                .build());

        Integer sampleOrderId = null;
        for (int i = 0; i < 5; i++) {
            Orders order = Orders.builder()
                    .user(user)
                    .orderDate(LocalDateTime.now().minusMinutes(i))
                    .status(OrderStatus.COMPLETED)
                    .build();
            order.setOrderItems(List.of(
                    OrderItem.builder().order(order).product(p1).quantity(1).priceAtOrderTime(10.0).build(),
                    OrderItem.builder().order(order).product(p2).quantity(2).priceAtOrderTime(20.0).build()
            ));
            Orders saved = orderRepository.save(order);
            if (sampleOrderId == null) {
                sampleOrderId = saved.getId();
            }
        }

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);

        // 1. Summary query for 5 orders (each with 2 items): must NOT execute 1 + 5 + 10 queries
        stats.clear();
        List<OrderResponseDto> summaries = orderService.getOrderSummaries(user);
        long summaryQueries = stats.getPrepareStatementCount();
        assertThat(summaries).hasSize(5);
        assertThat(summaries.get(0).getTotalPrice()).isEqualTo(50.0);
        assertThat(summaryQueries).isLessThanOrEqualTo(2L);

        // 2. Detail query for 1 order with 2 items + products: must execute at most 2 queries (EntityGraph)
        stats.clear();
        OrderDetailResponseDto detail = orderService.getOrderDetail(sampleOrderId, user);
        long detailQueries = stats.getPrepareStatementCount();
        assertThat(detail.getItems()).hasSize(2);
        assertThat(detailQueries).isLessThanOrEqualTo(2L);
    }

    @Test
    @DisplayName("UserService.getAllUsers(Pageable) uses batch fetching instead of N+1 role queries")
    void userPagination_MultipleUsers_UsesBatchFetchingInsteadOfNPlusOne() {
        for (int i = 0; i < 6; i++) {
            createUserAndGetToken("nplus1_page_user_" + i);
        }

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        stats.clear();

        Page<UserResponseDto> page = userService.getAllUsers(PageRequest.of(0, 20));
        long pageQueries = stats.getPrepareStatementCount();

        assertThat(page.getContent().size()).isGreaterThanOrEqualTo(6);
        assertThat(page.getContent().get(0).getRoles()).isNotEmpty();
        // 1 select users + optional 1 count + 1 batch IN(...) for roles + 1 batch/cart (never 1 + 6+)
        assertThat(pageQueries).isLessThanOrEqualTo(4L);
    }
}
