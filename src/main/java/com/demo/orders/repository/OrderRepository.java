package com.demo.orders.repository;

import com.demo.orders.model.Order;

import java.util.Optional;

/**
 * Persistence port for {@link Order} aggregates.
 *
 * <p>There is no unconditional write: each write states what it expects to find, and the store checks that and
 * writes in one atomic step. Implementations must keep this guarantee for all callers of the same store,
 * for example with a unique key for {@link #insert} and a conditional update for {@link #replace}.</p>
 */
public interface OrderRepository {

    /**
     * Stores a new order, only if no order with the same id exists. Atomic.
     *
     * @param order the order to store
     * @return {@code true} if the order was stored, {@code false} if the id is already in use and nothing changed
     */
    boolean insert(Order order);

    /**
     * Replaces a stored order, only if the stored order still equals {@code expected}. Atomic.
     *
     * @param expected the order as the caller last read it
     * @param updated  the order to store instead; must have the same id as {@code expected}
     * @return {@code true} if the order was replaced, {@code false} if it was changed or removed in the meantime
     *         and nothing changed
     * @throws IllegalArgumentException if the ids differ
     */
    boolean replace(Order expected, Order updated);

    /**
     * Looks up an order by id.
     *
     * @param orderId the order id
     * @return the order, or empty if none exists
     */
    Optional<Order> findById(String orderId);
}
