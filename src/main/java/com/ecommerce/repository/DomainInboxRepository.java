package com.ecommerce.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.DomainInboxEvent;

@Repository
public interface DomainInboxRepository extends JpaRepository<DomainInboxEvent, Long> {

    boolean existsByConsumerNameAndEventId(String consumerName, String eventId);

    long countByConsumerName(String consumerName);
}
