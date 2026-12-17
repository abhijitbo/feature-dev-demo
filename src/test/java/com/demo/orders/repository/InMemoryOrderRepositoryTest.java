package com.demo.orders.repository;

import com.demo.orders.model.Order;
import com.demo.orders.model.OrderItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link InMemoryOrderRepository}.
 *
 * <p>Cover the conditional writes added for Jira defect ATA-23: a write that does not match the stored order
 * changes nothing.</p>
 */
class InMemoryOrderRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-12-17T10:15:30Z");

    private final OrderRepository repository = new InMemoryOrderRepository();

    private static Order order(String id, String customerId) {
        return new Order(id, customerId, List.of(new OrderItem("P-1", BigDecimal.ONE, 1)));
    }

    @Test
    void insert_whenIdIsNew_storesOrder() {
        Order order = order("ORD-1", "CUST-1");

        assertTrue(repository.insert(order));
        assertEquals(Optional.of(order), repository.findById("ORD-1"));
    }

    @Test
    void insert_whenIdExists_returnsFalseAndKeepsStoredOrder() {
        Order stored = order("ORD-1", "CUST-1");
        repository.insert(stored);

        assertFalse(repository.insert(order("ORD-1", "CUST-2")));
        assertEquals(Optional.of(stored), repository.findById("ORD-1"));
    }

    @Test
    void replace_whenStoredOrderEqualsExpected_storesUpdatedOrder() {
        repository.insert(order("ORD-1", "CUST-1"));
        Order updated = order("ORD-1", "CUST-1").cancel("customer request", NOW);

        // "expected" is an equal copy: stores that rebuild orders on read never return the same instance.
        assertTrue(repository.replace(order("ORD-1", "CUST-1"), updated));
        assertEquals(Optional.of(updated), repository.findById("ORD-1"));
    }

    @Test
    void replace_whenStoredOrderChanged_returnsFalseAndKeepsStoredOrder() {
        Order placed = order("ORD-1", "CUST-1");
        repository.insert(placed);
        Order first = placed.cancel("customer request", NOW);
        repository.replace(placed, first);

        assertFalse(repository.replace(placed, placed.cancel("fraud check", NOW)));
        assertEquals(Optional.of(first), repository.findById("ORD-1"));
    }

    @Test
    void replace_whenOrderIsMissing_returnsFalseAndStoresNothing() {
        Order placed = order("ORD-404", "CUST-1");

        assertFalse(repository.replace(placed, placed.cancel("customer request", NOW)));
        assertEquals(Optional.empty(), repository.findById("ORD-404"));
    }

    @Test
    void replace_whenIdsDiffer_throwsIllegalArgumentException() {
        Order stored = order("ORD-1", "CUST-1");
        repository.insert(stored);

        assertThrows(IllegalArgumentException.class, () -> repository.replace(stored, order("ORD-2", "CUST-1")));
        assertEquals(Optional.of(stored), repository.findById("ORD-1"));
    }
}
