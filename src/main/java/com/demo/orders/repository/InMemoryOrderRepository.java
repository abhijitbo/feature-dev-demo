package com.demo.orders.repository;

import com.demo.orders.model.Order;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory {@link OrderRepository}, used for local runs and demos.
 */
public class InMemoryOrderRepository implements OrderRepository {

    private final Map<String, Order> orders = new ConcurrentHashMap<>();

    @Override
    public boolean insert(Order order) {
        return orders.putIfAbsent(order.id(), order) == null;
    }

    @Override
    public boolean replace(Order expected, Order updated) {
        if (!expected.id().equals(updated.id())) {
            throw new IllegalArgumentException("expected and updated must have the same id");
        }
        return orders.replace(expected.id(), expected, updated);
    }

    @Override
    public Optional<Order> findById(String orderId) {
        return Optional.ofNullable(orders.get(orderId));
    }
}
