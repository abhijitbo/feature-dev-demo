package com.demo.orders.service;

import com.demo.orders.discount.TieredDiscountPolicy;
import com.demo.orders.exception.OrderNotFoundException;
import com.demo.orders.model.CheckoutSummary;
import com.demo.orders.model.Customer;
import com.demo.orders.model.CustomerTier;
import com.demo.orders.model.Order;
import com.demo.orders.model.OrderItem;
import com.demo.orders.model.OrderStatus;
import com.demo.orders.repository.InMemoryOrderRepository;
import com.demo.orders.repository.OrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link OrderService}.
 *
 * <p>Checkout tests cover Jira story DEMO-95: Apply tiered discount to order total at checkout.</p>
 *
 * Acceptance criteria tested:
 * - AC-01: below 100.00 and STANDARD → no discount, total equals subtotal
 * - AC-02: volume discount 5% for 100.00–499.99, 10% for ≥ 500.00
 * - AC-03: loyalty percentage added to volume percentage, capped at 15%
 * - AC-04: summary values are BigDecimal at scale 2, HALF_UP
 * - AC-05: null order id, null customer or empty order → IllegalArgumentException
 *
 * <p>Placement-status and cancellation tests cover Jira story DEMO-96:
 * Allow customers to cancel a placed order with a reason.</p>
 *
 * Acceptance criteria tested:
 * - AC-01: a placed order is stored with status PLACED
 * - AC-02: cancelOrder stores status CANCELLED, the reason and the clock's instant
 * - AC-03: cancelling an already CANCELLED order → IllegalStateException, not saved again
 * - AC-04: unknown order id → OrderNotFoundException
 * - AC-05: null order id, null/blank reason or reason over 255 characters → IllegalArgumentException
 *
 * <p>Lost-update tests cover Jira defect ATA-23: an order change reported as successful must not be overwritten.
 * They use a real {@link InMemoryOrderRepository} because the defect is in how the service and the store interact.</p>
 */
@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-28T10:15:30Z");

    @Mock
    private OrderRepository orderRepository;

    private OrderService orderService;

    @BeforeEach
    void setUp() {
        orderService = new OrderService(orderRepository, new TieredDiscountPolicy(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static Order orderWith(OrderItem... items) {
        return new Order("ORD-1", "CUST-1", List.of(items));
    }

    @Test
    void placeOrder_whenOrderHasItems_savesOrder() {
        Order order = orderWith(new OrderItem("P-1", new BigDecimal("10.00"), 1));
        when(orderRepository.insert(order)).thenReturn(true);

        Order saved = orderService.placeOrder(order);

        assertSame(order, saved);
        verify(orderRepository).insert(order);
    }

    @Test
    void placeOrder_whenOrderHasNoItems_throwsIllegalArgumentException() {
        Order empty = orderWith();

        assertThrows(IllegalArgumentException.class, () -> orderService.placeOrder(empty));
        verify(orderRepository, never()).insert(any());
    }

    @Test
    void placeOrder_whenOrderIsNull_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> orderService.placeOrder(null));
    }

    // DEMO-96 AC-01

    @Test
    void placeOrder_whenNewOrder_storesStatusPlaced() {
        Order order = orderWith(new OrderItem("P-1", new BigDecimal("10.00"), 1));
        when(orderRepository.insert(any())).thenReturn(true);

        assertEquals(OrderStatus.PLACED, orderService.placeOrder(order).status());
    }

    @Test
    void placeOrder_whenOrderIsCancelled_throwsIllegalArgumentException() {
        Order cancelled = orderWith(new OrderItem("P-1", BigDecimal.ONE, 1)).cancel("duplicate", NOW);

        assertThrows(IllegalArgumentException.class, () -> orderService.placeOrder(cancelled));
        verify(orderRepository, never()).insert(any());
    }

    // DEMO-96 AC-02

    @Test
    void cancelOrder_whenPlaced_savesCancelledOrderWithReasonAndClockTime() {
        Order placed = orderWith(new OrderItem("P-1", new BigDecimal("10.00"), 2));
        when(orderRepository.findById("ORD-1")).thenReturn(Optional.of(placed));
        when(orderRepository.replace(any(), any())).thenReturn(true);

        Order cancelled = orderService.cancelOrder("ORD-1", "Ordered by mistake");

        Order expected = new Order("ORD-1", "CUST-1", placed.items(), OrderStatus.CANCELLED, "Ordered by mistake", NOW);
        assertEquals(expected, cancelled);
        verify(orderRepository).replace(placed, expected);
    }

    @Test
    void cancelOrder_whenReasonIsExactlyMaxLength_cancelsOrder() {
        String reason = "x".repeat(OrderService.MAX_CANCELLATION_REASON_LENGTH);
        when(orderRepository.findById("ORD-1"))
                .thenReturn(Optional.of(orderWith(new OrderItem("P-1", BigDecimal.ONE, 1))));
        when(orderRepository.replace(any(), any())).thenReturn(true);

        assertEquals(reason, orderService.cancelOrder("ORD-1", reason).cancellationReason());
    }

    // DEMO-96 AC-03

    @Test
    void cancelOrder_whenAlreadyCancelled_throwsIllegalStateException() {
        Order cancelled = orderWith(new OrderItem("P-1", BigDecimal.ONE, 1)).cancel("first", NOW);
        when(orderRepository.findById("ORD-1")).thenReturn(Optional.of(cancelled));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> orderService.cancelOrder("ORD-1", "second"));
        assertTrue(e.getMessage().contains("ORD-1"));
        assertTrue(e.getMessage().contains("CANCELLED"));
        verify(orderRepository, never()).replace(any(), any());
    }

    // DEMO-96 AC-04

    @Test
    void cancelOrder_whenOrderMissing_throwsOrderNotFoundException() {
        when(orderRepository.findById("ORD-404")).thenReturn(Optional.empty());

        assertThrows(OrderNotFoundException.class, () -> orderService.cancelOrder("ORD-404", "no longer needed"));
        verify(orderRepository, never()).replace(any(), any());
    }

    // DEMO-96 AC-05

    @Test
    void cancelOrder_whenOrderIdIsNull_throwsIllegalArgumentException() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> orderService.cancelOrder(null, "no longer needed"));
        assertTrue(e.getMessage().contains("orderId"));
        verifyNoInteractions(orderRepository);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t\n"})
    void cancelOrder_whenReasonIsNullOrBlank_throwsIllegalArgumentException(String reason) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> orderService.cancelOrder("ORD-1", reason));
        assertTrue(e.getMessage().contains("reason"));
        verifyNoInteractions(orderRepository);
    }

    @Test
    void cancelOrder_whenReasonTooLong_throwsIllegalArgumentException() {
        String reason = "x".repeat(OrderService.MAX_CANCELLATION_REASON_LENGTH + 1);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> orderService.cancelOrder("ORD-1", reason));
        assertTrue(e.getMessage().contains("255"));
        verifyNoInteractions(orderRepository);
    }

    // ATA-23: every successful change is kept, also when callers act at the same time.

    @Test
    void cancelOrder_whenTwoCallersReadBeforeEitherWrites_onlyOneSucceeds() throws Exception {
        OrderRepository store = storeWhereFirstTwoReadsMeet();
        Order placed = orderWith(new OrderItem("P-1", new BigDecimal("10.00"), 1));
        new OrderService(store).placeOrder(placed);
        // Two service instances: the guarantee must come from the store, not from a lock inside one service.
        OrderService first = new OrderService(store);
        OrderService second = new OrderService(store);

        List<Object> outcomes = runTogether(List.of(
                () -> first.cancelOrder("ORD-1", "customer request"),
                () -> second.cancelOrder("ORD-1", "fraud check")));

        Order winner = assertOneSucceedsAndOthersAreRejected(outcomes);
        assertEquals(winner, new OrderService(store).getOrder("ORD-1"));
    }

    @Test
    void cancelOrder_whenOrderChangedButStillPlaced_cancelsTheCurrentOrder() {
        Order read = orderWith(new OrderItem("P-1", BigDecimal.ONE, 1));
        Order current = orderWith(new OrderItem("P-1", BigDecimal.ONE, 2));
        when(orderRepository.findById("ORD-1")).thenReturn(Optional.of(read), Optional.of(current));
        when(orderRepository.replace(any(), any())).thenReturn(false, true);

        Order cancelled = orderService.cancelOrder("ORD-1", "customer request");

        assertEquals(current.cancel("customer request", NOW), cancelled);
        verify(orderRepository).replace(current, cancelled);
    }

    @Test
    void placeOrder_whenIdBelongsToCancelledOrder_isRejectedAndKeepsExistingOrder() {
        OrderService service = new OrderService(new InMemoryOrderRepository());
        service.placeOrder(orderWith(new OrderItem("P-1", new BigDecimal("10.00"), 1)));
        Order cancelled = service.cancelOrder("ORD-1", "customer request");
        Order reused = new Order("ORD-1", "CUST-2", List.of(new OrderItem("P-2", new BigDecimal("99.00"), 1)));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> service.placeOrder(reused));

        assertTrue(e.getMessage().contains("ORD-1"));
        assertEquals(cancelled, service.getOrder("ORD-1"));
    }

    @Test
    void placeOrder_whenIdBelongsToPlacedOrder_isRejectedAndKeepsExistingOrder() {
        OrderService service = new OrderService(new InMemoryOrderRepository());
        Order placed = service.placeOrder(orderWith(new OrderItem("P-1", new BigDecimal("10.00"), 1)));
        Order reused = new Order("ORD-1", "CUST-2", List.of(new OrderItem("P-2", new BigDecimal("99.00"), 1)));

        assertThrows(IllegalStateException.class, () -> service.placeOrder(reused));
        assertEquals(placed, service.getOrder("ORD-1"));
    }

    @Test
    void placeOrder_whenManyCallersUseSameNewId_onlyOneSucceeds() throws Exception {
        OrderRepository store = new InMemoryOrderRepository();
        List<Callable<Order>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Order order = new Order("ORD-1", "CUST-" + i, List.of(new OrderItem("P-1", BigDecimal.ONE, 1)));
            calls.add(() -> new OrderService(store).placeOrder(order));
        }

        Order winner = assertOneSucceedsAndOthersAreRejected(runTogether(calls));

        assertEquals(winner, new OrderService(store).getOrder("ORD-1"));
    }

    /**
     * Returns a real store whose first two reads wait for each other, so both callers always see the order
     * before either one writes. Later reads do not wait, which lets a caller read again after a conflict.
     */
    private static OrderRepository storeWhereFirstTwoReadsMeet() {
        OrderRepository store = spy(new InMemoryOrderRepository());
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);
        AtomicInteger reads = new AtomicInteger();
        doAnswer(invocation -> {
            Object found = invocation.callRealMethod();
            if (reads.incrementAndGet() <= 2) {
                bothHaveRead.await(10, TimeUnit.SECONDS);
            }
            return found;
        }).when(store).findById("ORD-1");
        return store;
    }

    /** Starts all calls together and returns, per call, the order it returned or the exception it threw. */
    private static List<Object> runTogether(List<Callable<Order>> calls) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Order>> futures = new ArrayList<>();
            for (Callable<Order> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Order> future : futures) {
                try {
                    outcomes.add(future.get());
                } catch (ExecutionException e) {
                    outcomes.add(e.getCause());
                }
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    private static Order assertOneSucceedsAndOthersAreRejected(List<Object> outcomes) {
        List<Object> orders = outcomes.stream().filter(Order.class::isInstance).toList();
        assertEquals(1, orders.size(), () -> "exactly one call must succeed but got " + outcomes);
        outcomes.stream().filter(outcome -> !(outcome instanceof Order))
                .forEach(outcome -> assertInstanceOf(IllegalStateException.class, outcome));
        return (Order) orders.get(0);
    }

    @Test
    void getOrder_whenOrderExists_returnsOrder() {
        Order order = orderWith(new OrderItem("P-1", BigDecimal.ONE, 1));
        when(orderRepository.findById("ORD-1")).thenReturn(Optional.of(order));

        assertSame(order, orderService.getOrder("ORD-1"));
    }

    @Test
    void getOrder_whenOrderMissing_throwsOrderNotFoundException() {
        when(orderRepository.findById("ORD-404")).thenReturn(Optional.empty());

        assertThrows(OrderNotFoundException.class, () -> orderService.getOrder("ORD-404"));
    }

    // ATA-21: getOrder(null) must fail with IllegalArgumentException, not a NullPointerException from the repository.

    @Test
    void getOrder_whenOrderIdIsNull_throwsIllegalArgumentException() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> orderService.getOrder(null));

        assertEquals("orderId must not be null", e.getMessage());
        verifyNoInteractions(orderRepository);
    }

    @Test
    void getOrder_whenOrderIdIsEmpty_throwsOrderNotFoundException() {
        when(orderRepository.findById("")).thenReturn(Optional.empty());

        assertThrows(OrderNotFoundException.class, () -> orderService.getOrder(""));
    }

    @Test
    void calculateSubtotal_whenMultipleItems_returnsSumOfLineTotals() {
        Order order = orderWith(
                new OrderItem("P-1", new BigDecimal("19.99"), 2),
                new OrderItem("P-2", new BigDecimal("5.005"), 1));

        assertEquals(new BigDecimal("44.99"), orderService.calculateSubtotal(order));
    }

    @Test
    void calculateSubtotal_whenNoItems_returnsZero() {
        assertEquals(new BigDecimal("0.00"), orderService.calculateSubtotal(orderWith()));
    }

    private static Customer customer(CustomerTier tier) {
        return new Customer("CUST-1", tier);
    }

    private CheckoutSummary checkoutSingleItem(String price, CustomerTier tier) {
        Order order = orderWith(new OrderItem("P-1", new BigDecimal(price), 1));
        when(orderRepository.findById("ORD-1")).thenReturn(Optional.of(order));
        return orderService.checkout("ORD-1", customer(tier));
    }

    private static void assertSummary(CheckoutSummary summary, String subtotal, String percent,
                                      String discountAmount, String total) {
        assertEquals(new BigDecimal(subtotal), summary.subtotal());
        assertEquals(new BigDecimal(percent), summary.discountPercent());
        assertEquals(new BigDecimal(discountAmount), summary.discountAmount());
        assertEquals(new BigDecimal(total), summary.total());
    }

    // AC-01

    @Test
    void checkout_whenBelowThresholdAndStandard_appliesNoDiscount() {
        assertSummary(checkoutSingleItem("99.99", CustomerTier.STANDARD), "99.99", "0.00", "0.00", "99.99");
    }

    @Test
    void checkout_whenSubtotalIsZero_returnsZeroTotal() {
        assertSummary(checkoutSingleItem("0.00", CustomerTier.GOLD), "0.00", "5.00", "0.00", "0.00");
    }

    // AC-02

    @Test
    void checkout_whenSubtotalExactly100_appliesFivePercent() {
        assertSummary(checkoutSingleItem("100.00", CustomerTier.STANDARD), "100.00", "5.00", "5.00", "95.00");
    }

    @Test
    void checkout_whenSubtotalJustBelow500_appliesFivePercentRoundedHalfUp() {
        // 499.99 × 5% = 24.9995 → 25.00
        assertSummary(checkoutSingleItem("499.99", CustomerTier.STANDARD), "499.99", "5.00", "25.00", "474.99");
    }

    @Test
    void checkout_whenSubtotalExactly500_appliesTenPercent() {
        assertSummary(checkoutSingleItem("500.00", CustomerTier.STANDARD), "500.00", "10.00", "50.00", "450.00");
    }

    // AC-03

    @Test
    void checkout_whenSilverCustomer_addsTwoPercentToVolume() {
        assertSummary(checkoutSingleItem("100.00", CustomerTier.SILVER), "100.00", "7.00", "7.00", "93.00");
    }

    @Test
    void checkout_whenGoldCustomerBelowVolumeThreshold_appliesLoyaltyOnly() {
        // 99.99 × 5% = 4.9995 → 5.00
        assertSummary(checkoutSingleItem("99.99", CustomerTier.GOLD), "99.99", "5.00", "5.00", "94.99");
    }

    @Test
    void checkout_whenGoldCustomerAndLargeOrder_capsAtFifteenPercent() {
        assertSummary(checkoutSingleItem("1000.00", CustomerTier.GOLD), "1000.00", "15.00", "150.00", "850.00");
    }

    @Test
    void checkout_whenCustomPolicy_appliesPolicyPercent() {
        OrderService service = new OrderService(orderRepository, (subtotal, customer) -> new BigDecimal("15"));
        when(orderRepository.findById("ORD-1"))
                .thenReturn(Optional.of(orderWith(new OrderItem("P-1", new BigDecimal("200.00"), 1))));

        assertSummary(service.checkout("ORD-1", customer(CustomerTier.STANDARD)), "200.00", "15.00", "30.00", "170.00");
    }

    // AC-04

    @Test
    void checkout_whenFractionalPrices_returnsAllValuesAtScaleTwo() {
        // 33.335 × 3 = 100.005 → subtotal 100.01; 5% = 5.0005 → 5.00
        Order order = orderWith(new OrderItem("P-1", new BigDecimal("33.335"), 3));
        when(orderRepository.findById("ORD-1")).thenReturn(Optional.of(order));

        CheckoutSummary summary = orderService.checkout("ORD-1", customer(CustomerTier.STANDARD));

        assertSummary(summary, "100.01", "5.00", "5.00", "95.01");
        assertEquals(2, summary.subtotal().scale());
        assertEquals(2, summary.discountPercent().scale());
        assertEquals(2, summary.discountAmount().scale());
        assertEquals(2, summary.total().scale());
    }

    // AC-05

    @Test
    void checkout_whenOrderIdIsNull_throwsIllegalArgumentException() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> orderService.checkout(null, customer(CustomerTier.GOLD)));
        assertTrue(e.getMessage().contains("orderId"));
        verify(orderRepository, never()).findById(any());
    }

    @Test
    void checkout_whenCustomerIsNull_throwsIllegalArgumentException() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> orderService.checkout("ORD-1", null));
        assertTrue(e.getMessage().contains("customer"));
    }

    @Test
    void checkout_whenOrderHasNoItems_throwsIllegalArgumentException() {
        when(orderRepository.findById("ORD-1")).thenReturn(Optional.of(orderWith()));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> orderService.checkout("ORD-1", customer(CustomerTier.GOLD)));
        assertTrue(e.getMessage().contains("at least one item"));
    }

    @Test
    void checkout_whenOrderMissing_throwsOrderNotFoundException() {
        when(orderRepository.findById("ORD-404")).thenReturn(Optional.empty());

        assertThrows(OrderNotFoundException.class,
                () -> orderService.checkout("ORD-404", customer(CustomerTier.GOLD)));
    }
}
