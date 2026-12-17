package com.demo.orders.service;

import com.demo.orders.discount.DiscountPolicy;
import com.demo.orders.discount.TieredDiscountPolicy;
import com.demo.orders.exception.OrderNotFoundException;
import com.demo.orders.model.CheckoutSummary;
import com.demo.orders.model.Customer;
import com.demo.orders.model.Order;
import com.demo.orders.model.OrderItem;
import com.demo.orders.model.OrderStatus;
import com.demo.orders.repository.OrderRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Application service for placing, pricing and cancelling orders.
 */
public class OrderService {

    private static final Logger LOG = Logger.getLogger(OrderService.class.getName());

    /** Scale used for all monetary values. */
    public static final int MONEY_SCALE = 2;
    /** Rounding mode used for all monetary values. */
    public static final RoundingMode MONEY_ROUNDING = RoundingMode.HALF_UP;
    /** Maximum length of a cancellation reason. */
    public static final int MAX_CANCELLATION_REASON_LENGTH = 255;

    private final OrderRepository orderRepository;
    private final DiscountPolicy discountPolicy;
    private final Clock clock;

    /**
     * Creates the service with the default {@link TieredDiscountPolicy}.
     *
     * @param orderRepository repository used to load and store orders
     * @throws NullPointerException if {@code orderRepository} is null
     */
    public OrderService(OrderRepository orderRepository) {
        this(orderRepository, new TieredDiscountPolicy());
    }

    /**
     * Creates the service using the system UTC clock.
     *
     * @param orderRepository repository used to load and store orders
     * @param discountPolicy  policy deciding the discount applied at checkout
     * @throws NullPointerException if an argument is null
     * @since DEMO-95
     */
    public OrderService(OrderRepository orderRepository, DiscountPolicy discountPolicy) {
        this(orderRepository, discountPolicy, Clock.systemUTC());
    }

    /**
     * Creates the service.
     *
     * @param orderRepository repository used to load and store orders
     * @param discountPolicy  policy deciding the discount applied at checkout
     * @param clock           clock used to timestamp cancellations
     * @throws NullPointerException if an argument is null
     * @since DEMO-96
     */
    public OrderService(OrderRepository orderRepository, DiscountPolicy discountPolicy, Clock clock) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.discountPolicy = Objects.requireNonNull(discountPolicy, "discountPolicy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Validates and stores a new order.
     *
     * @param order the order to place; must have status {@link OrderStatus#PLACED}
     * @return the stored order
     * @throws IllegalArgumentException if the order is null, has no items, or is not {@code PLACED}
     * @throws IllegalStateException    if an order with the same id already exists, whatever its status
     */
    public Order placeOrder(Order order) {
        if (order == null) {
            throw new IllegalArgumentException("order must not be null");
        }
        if (order.items().isEmpty()) {
            throw new IllegalArgumentException("order must contain at least one item");
        }
        if (order.status() != OrderStatus.PLACED) {
            throw new IllegalArgumentException("order to place must have status PLACED but was " + order.status());
        }
        LOG.info(() -> "Placing order " + order.id() + " for customer " + order.customerId());
        if (!orderRepository.insert(order)) {
            throw new IllegalStateException(
                    "order " + order.id() + " cannot be placed because an order with this id already exists");
        }
        return order;
    }

    /**
     * Loads an order by id.
     *
     * @param orderId the order id
     * @return the order
     * @throws IllegalArgumentException if {@code orderId} is null
     * @throws OrderNotFoundException   if no order exists with that id
     */
    public Order getOrder(String orderId) {
        // ATA-21: the repository may reject a null key with a NullPointerException, so validate here like checkout/cancelOrder.
        if (orderId == null) {
            throw new IllegalArgumentException("orderId must not be null");
        }
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));
    }

    /**
     * Calculates the order subtotal: the sum of all line totals, before any discount.
     *
     * @param order the order to price
     * @return the subtotal at {@link #MONEY_SCALE} decimal places
     * @throws IllegalArgumentException if the order is null
     */
    public BigDecimal calculateSubtotal(Order order) {
        if (order == null) {
            throw new IllegalArgumentException("order must not be null");
        }
        return order.items().stream()
                .map(OrderItem::lineTotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(MONEY_SCALE, MONEY_ROUNDING);
    }

    /**
     * Prices an order at checkout, applying the discount decided by the {@link DiscountPolicy}.
     *
     * <p>All values in the result are scaled to {@link #MONEY_SCALE} decimal places
     * using {@link #MONEY_ROUNDING}.</p>
     *
     * @param orderId  id of the order to check out
     * @param customer the customer checking out
     * @return subtotal, discount percentage, discount amount and total payable
     * @throws IllegalArgumentException if {@code orderId} or {@code customer} is null, or the order has no items
     * @throws OrderNotFoundException   if no order exists with that id
     * @since DEMO-95
     */
    public CheckoutSummary checkout(String orderId, Customer customer) {
        if (orderId == null) {
            throw new IllegalArgumentException("orderId must not be null");
        }
        if (customer == null) {
            throw new IllegalArgumentException("customer must not be null");
        }
        Order order = getOrder(orderId);
        if (order.items().isEmpty()) {
            throw new IllegalArgumentException("order " + orderId + " must contain at least one item");
        }

        BigDecimal subtotal = calculateSubtotal(order);
        BigDecimal discountPercent = discountPolicy.discountPercent(subtotal, customer)
                .setScale(MONEY_SCALE, MONEY_ROUNDING);
        // DEMO-95: percent → fraction via movePointLeft avoids a non-terminating division; round once at the end (BR-4).
        BigDecimal discountAmount = subtotal.multiply(discountPercent.movePointLeft(2))
                .setScale(MONEY_SCALE, MONEY_ROUNDING);
        BigDecimal total = subtotal.subtract(discountAmount);

        LOG.info(() -> "Checkout of order " + orderId + " for customer " + customer.id()
                + ": " + discountPercent + "% discount");
        return new CheckoutSummary(subtotal, discountPercent, discountAmount, total);
    }

    /**
     * Cancels a placed order, recording the reason and the current time from the service clock.
     *
     * @param orderId id of the order to cancel
     * @param reason  why the order is cancelled; not blank, at most {@link #MAX_CANCELLATION_REASON_LENGTH} characters
     * @return the cancelled order as stored
     * @throws IllegalArgumentException if {@code orderId} is null, or {@code reason} is null, blank or too long
     * @throws OrderNotFoundException   if no order exists with that id
     * @throws IllegalStateException    if the order is not {@link OrderStatus#PLACED}
     * @since DEMO-96
     */
    public Order cancelOrder(String orderId, String reason) {
        if (orderId == null) {
            throw new IllegalArgumentException("orderId must not be null");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("cancellation reason must not be blank");
        }
        if (reason.length() > MAX_CANCELLATION_REASON_LENGTH) {
            throw new IllegalArgumentException("cancellation reason must be at most "
                    + MAX_CANCELLATION_REASON_LENGTH + " characters but was " + reason.length());
        }
        // ATA-23: if the order changed after it was read, read it again so the status check runs on the current order.
        while (true) {
            Order order = getOrder(orderId);
            if (order.status() != OrderStatus.PLACED) {
                throw new IllegalStateException(
                        "order " + orderId + " cannot be cancelled because its status is " + order.status());
            }

            LOG.info(() -> "Cancelling order " + orderId + " for customer " + order.customerId());
            Order cancelled = order.cancel(reason, clock.instant());
            if (orderRepository.replace(order, cancelled)) {
                return cancelled;
            }
        }
    }
}
