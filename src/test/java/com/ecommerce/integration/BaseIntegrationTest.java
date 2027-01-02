package com.ecommerce.integration;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.repository.InventoryRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.RoleRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.security.CustomUserDetails;
import com.ecommerce.utils.JwtUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
public abstract class BaseIntegrationTest {

    protected static final MySQLContainer<?> MYSQL_CONTAINER;
    protected static final GenericContainer<?> REDIS_AUTH_CONTAINER;
    protected static final GenericContainer<?> REDIS_CACHE_CONTAINER;
    protected static final RabbitMQContainer RABBITMQ_CONTAINER;

    static {
        MYSQL_CONTAINER = new MySQLContainer<>("mysql:8.0.36")
                .withDatabaseName("ecommerce_integration_db")
                .withUsername("testuser")
                .withPassword("testpass");
        MYSQL_CONTAINER.start();

        REDIS_AUTH_CONTAINER = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                .withCommand("redis-server", "--maxmemory", "128mb", "--maxmemory-policy", "noeviction")
                .withExposedPorts(6379);
        REDIS_AUTH_CONTAINER.start();

        REDIS_CACHE_CONTAINER = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                .withCommand("redis-server", "--maxmemory", "256mb", "--maxmemory-policy", "allkeys-lru")
                .withExposedPorts(6379);
        REDIS_CACHE_CONTAINER.start();

        RABBITMQ_CONTAINER = new RabbitMQContainer(DockerImageName.parse("rabbitmq:3.13-management-alpine"));
        RABBITMQ_CONTAINER.start();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL_CONTAINER::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL_CONTAINER::getUsername);
        registry.add("spring.datasource.password", MYSQL_CONTAINER::getPassword);
        registry.add("spring.datasource.driverClassName", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.MySQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "update");
        registry.add("spring.data.redis.host", REDIS_CACHE_CONTAINER::getHost);
        registry.add("spring.data.redis.port", () -> REDIS_CACHE_CONTAINER.getMappedPort(6379));
        registry.add("app.redis.auth.host", REDIS_AUTH_CONTAINER::getHost);
        registry.add("app.redis.auth.port", () -> REDIS_AUTH_CONTAINER.getMappedPort(6379));
        registry.add("app.auth.projection.startup-recovery.enabled", () -> "true");
        registry.add("spring.rabbitmq.host", RABBITMQ_CONTAINER::getHost);
        registry.add("spring.rabbitmq.port", RABBITMQ_CONTAINER::getAmqpPort);
        registry.add("spring.rabbitmq.username", RABBITMQ_CONTAINER::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBITMQ_CONTAINER::getAdminPassword);
        registry.add("spring.rabbitmq.listener.simple.auto-startup", () -> "true");
        registry.add("app.eda.consumer-retry-delay-ms", () -> "500");
    }

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected RoleRepository roleRepository;

    @Autowired
    protected UserRepository userRepository;

    @Autowired
    protected ProductRepository productRepository;

    @Autowired
    protected InventoryRepository inventoryRepository;

    @Autowired
    protected PasswordEncoder passwordEncoder;

    @Autowired
    protected JwtUtils jwtUtils;

    @BeforeEach
    void ensureRolesExist() {
        if (roleRepository.findByName("USER").isEmpty()) {
            roleRepository.save(Role.builder().name("USER").description("User Role").build());
        }
        if (roleRepository.findByName("ADMIN").isEmpty()) {
            roleRepository.save(Role.builder().name("ADMIN").description("Admin Role").build());
        }
    }

    protected HttpHeaders createAuthHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null && !token.isBlank()) {
            headers.setBearerAuth(token);
        }
        return headers;
    }

    protected String createUserAndGetToken(String username) {
        SignUpRequest request = SignUpRequest.builder()
                .name("User " + username)
                .userName(username)
                .email(username + "@example.com")
                .password("Password123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", request, JsonNode.class);

        SignInRequest signIn = SignInRequest.builder()
                .userName(username)
                .password("Password123!")
                .build();
        ResponseEntity<JsonNode> res = restTemplate.postForEntity("/api/auth/signin", signIn, JsonNode.class);
        return res.getBody().get("data").get("token").asText();
    }

    protected String createAdminAndGetToken(String adminUsername) {
        Role adminRole = roleRepository.findFirstByName("ADMIN")
                .orElseGet(() -> roleRepository.save(Role.builder().name("ADMIN").description("Admin Role").build()));
        User admin = User.builder()
                .name("Admin " + adminUsername)
                .userName(adminUsername)
                .password(passwordEncoder.encode("AdminPass123!"))
                .email(adminUsername + "@example.com")
                .roles(List.of(adminRole))
                .deleted(false)
                .build();
        User savedAdmin = userRepository.saveAndFlush(admin);

        CustomUserDetails userDetails = new CustomUserDetails(savedAdmin);
        return jwtUtils.generateToken(userDetails, UUID.randomUUID().toString());
    }
}
