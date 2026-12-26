package com.tomato;

import com.tomato.actor.*;
import com.tomato.auth.Role;
import com.tomato.auth.UserPrincipal;
import com.tomato.common.ApiException;
import com.tomato.dispatch.*;
import com.tomato.order.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency & race-condition integration tests for dispatch invariants:
 * 1. Never assign one order to two riders.
 * 2. Never exceed a rider's carrying capacity.
 * 3. Never create duplicate orders under concurrent retries with the same Idempotency-Key.
 */
@SpringBootTest
@ActiveProfiles("test")
class DispatchRaceIntegrationTest {

    @Autowired UserRepository userRepository;
    @Autowired CustomerRepository customerRepository;
    @Autowired RestaurantRepository restaurantRepository;
    @Autowired RiderRepository riderRepository;
    @Autowired OrderRepository orderRepository;
    @Autowired OrderService orderService;
    @Autowired DispatchOfferRepository offerRepository;
    @Autowired DispatchService dispatchService;

    private record Fixture(CustomerEntity customer, RestaurantEntity restaurant, UserPrincipal customerPrincipal) {}

    private Fixture createBaseFixture(double lat, double lng) {
        Instant now = Instant.now();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        UserEntity cu = userRepository.saveAndFlush(new UserEntity(
                UUID.randomUUID(), "race-cust-" + tag + "@tomato.local", "hash", Role.CUSTOMER, "Race Customer", now));
        CustomerEntity customer = customerRepository.saveAndFlush(new CustomerEntity(
                UUID.randomUUID(), cu.getId(), lat + 0.01, lng + 0.01, now));
        UserEntity ru = userRepository.saveAndFlush(new UserEntity(
                UUID.randomUUID(), "race-rest-" + tag + "@tomato.local", "hash", Role.RESTAURANT, "Race Kitchen", now));
        RestaurantEntity restaurant = restaurantRepository.saveAndFlush(new RestaurantEntity(
                UUID.randomUUID(), ru.getId(), "Race Kitchen", lat, lng, now));
        return new Fixture(customer, restaurant, new UserPrincipal(cu.getId(), cu.getEmail(), Role.CUSTOMER, customer.getId()));
    }

    private RiderEntity createRider(int capacity, double lat, double lng) {
        Instant now = Instant.now();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        UserEntity u = userRepository.saveAndFlush(new UserEntity(
                UUID.randomUUID(), "race-rider-" + tag + "@tomato.local", "hash", Role.RIDER, "Race Rider", now));
        return riderRepository.saveAndFlush(new RiderEntity(
                UUID.randomUUID(), u.getId(), capacity, true, lat, lng, now, now));
    }

    private OrderEntity createReadyOrder(CustomerEntity c, RestaurantEntity r) {
        Instant now = Instant.now();
        OrderEntity o = new OrderEntity();
        o.setId(UUID.randomUUID());
        o.setCustomerId(c.getId());
        o.setRestaurantId(r.getId());
        o.setStatus(OrderStatus.READY);
        o.setPaymentStatus(PaymentStatus.SUCCEEDED);
        o.setTotal(new BigDecimal("299.00"));
        o.setPickupLat(r.getLat());
        o.setPickupLng(r.getLng());
        o.setDropoffLat(r.getLat() + 0.01);
        o.setDropoffLng(r.getLng() + 0.01);
        o.setIdempotencyKey("race-" + UUID.randomUUID());
        o.setRequestHash("hash-" + UUID.randomUUID());
        o.setPaidAt(now);
        o.setAcceptedAt(now);
        o.setReadyAt(now);
        o.setCreatedAt(now);
        o.setUpdatedAt(now);
        return orderRepository.saveAndFlush(o);
    }

    @Test
    void concurrentAcceptSameOrder_strictlyOneRiderWins() throws Exception {
        Fixture f = createBaseFixture(28.6139, 77.2090);
        OrderEntity order = createReadyOrder(f.customer(), f.restaurant());

        int competingRiders = 8;
        List<RiderEntity> riders = new ArrayList<>();
        List<DispatchOfferEntity> offers = new ArrayList<>();
        Instant now = Instant.now();

        for (int i = 0; i < competingRiders; i++) {
            RiderEntity rider = createRider(2, 28.6140, 77.2091);
            riders.add(rider);
            offers.add(offerRepository.saveAndFlush(new DispatchOfferEntity(
                    UUID.randomUUID(), order.getId(), rider.getId(), 50.0, 1, now, now.plusSeconds(30)
            )));
        }

        ExecutorService pool = Executors.newFixedThreadPool(competingRiders);
        CountDownLatch ready = new CountDownLatch(competingRiders);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < competingRiders; i++) {
            final RiderEntity rider = riders.get(i);
            final DispatchOfferEntity offer = offers.get(i);
            final UserPrincipal principal = new UserPrincipal(rider.getUserId(), "r@tomato.local", Role.RIDER, rider.getId());
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    dispatchService.acceptOffer(principal, rider.getId(), offer.getId());
                    wins.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus().value() == 409) {
                        conflicts.incrementAndGet();
                    } else {
                        throw ex;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        for (Future<?> fut : futures) {
            fut.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(wins.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(competingRiders - 1);

        OrderEntity refreshed = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(refreshed.getAssignedRiderId()).isNotNull();

        long totalLoadedRiders = riders.stream()
                .map(r -> riderRepository.findById(r.getId()).orElseThrow().getActiveLoad())
                .mapToInt(Integer::intValue)
                .sum();
        assertThat(totalLoadedRiders).isEqualTo(1);
    }

    @Test
    void concurrentAcceptExceedingCapacity_neverExceedsRiderCapacity() throws Exception {
        Fixture f = createBaseFixture(19.0760, 72.8777);
        int capacity = 2;
        int totalOrders = 6;
        RiderEntity rider = createRider(capacity, 19.0761, 72.8778);
        UserPrincipal riderPrincipal = new UserPrincipal(rider.getUserId(), "cap@tomato.local", Role.RIDER, rider.getId());

        Instant now = Instant.now();
        List<DispatchOfferEntity> offers = new ArrayList<>();
        for (int i = 0; i < totalOrders; i++) {
            OrderEntity order = createReadyOrder(f.customer(), f.restaurant());
            offers.add(offerRepository.saveAndFlush(new DispatchOfferEntity(
                    UUID.randomUUID(), order.getId(), rider.getId(), 40.0, 1, now, now.plusSeconds(30)
            )));
        }

        ExecutorService pool = Executors.newFixedThreadPool(totalOrders);
        CountDownLatch ready = new CountDownLatch(totalOrders);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger capacityRejections = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (DispatchOfferEntity offer : offers) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    dispatchService.acceptOffer(riderPrincipal, rider.getId(), offer.getId());
                    wins.incrementAndGet();
                } catch (ApiException ex) {
                    if ("RIDER_AT_CAPACITY".equals(ex.getCode())) {
                        capacityRejections.incrementAndGet();
                    } else {
                        throw ex;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        for (Future<?> fut : futures) {
            fut.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(wins.get()).isEqualTo(capacity);
        assertThat(capacityRejections.get()).isEqualTo(totalOrders - capacity);

        RiderEntity refreshedRider = riderRepository.findById(rider.getId()).orElseThrow();
        assertThat(refreshedRider.getActiveLoad()).isEqualTo(capacity);
    }

    @Test
    void concurrentDuplicateOrderCreation_returnsSingleOrderId() throws Exception {
        Fixture f = createBaseFixture(17.3850, 78.4867);
        int threads = 8;
        String sharedKey = "concurrent-idem-" + UUID.randomUUID();
        OrderDtos.CreateOrderRequest req = new OrderDtos.CreateOrderRequest(
                f.restaurant().getId(), null,
                List.of(new OrderDtos.OrderItemInput("Biryani", 2, new BigDecimal("220.00"))),
                new BigDecimal("440.00"),
                null, null, null, null, null
        );

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<UUID> returnedIds = new ConcurrentLinkedQueue<>();

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    var result = orderService.createOrder(f.customerPrincipal(), sharedKey, req);
                    returnedIds.add(result.order().id());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        for (Future<?> fut : futures) {
            fut.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(returnedIds).hasSize(threads);
        assertThat(returnedIds.stream().distinct().count()).isEqualTo(1);
    }

    @Test
    void lateAcceptAfterTimeout_commitsExpiryAndRequeuesToNextRider() throws Exception {
        Fixture f = createBaseFixture(22.5726, 88.3639);
        RiderEntity rider1 = createRider(2, 22.5727, 88.3640);
        RiderEntity rider2 = createRider(2, 22.5800, 88.3700);
        OrderEntity order = createReadyOrder(f.customer(), f.restaurant());

        Instant now = Instant.now();
        DispatchOfferEntity expiredOffer = offerRepository.saveAndFlush(new DispatchOfferEntity(
                UUID.randomUUID(), order.getId(), rider1.getId(), 20.0, 1,
                now.minusSeconds(35), now.minusSeconds(5)
        ));

        UserPrincipal r1Principal = new UserPrincipal(rider1.getUserId(), "r1@tomato.local", Role.RIDER, rider1.getId());
        ApiException thrown = null;
        try {
            dispatchService.acceptOffer(r1Principal, rider1.getId(), expiredOffer.getId());
        } catch (ApiException ex) {
            thrown = ex;
        }
        assertThat(thrown).isNotNull();
        assertThat(thrown.getCode()).isEqualTo("OFFER_EXPIRED");

        // Critical invariant: expiry + re-queue MUST be COMMITTED (not rolled back!)
        DispatchOfferEntity afterOffer = offerRepository.findById(expiredOffer.getId()).orElseThrow();
        assertThat(afterOffer.getStatus()).isEqualTo(DispatchOfferStatus.EXPIRED);
        assertThat(afterOffer.getRespondedAt()).isNotNull();

        OrderEntity afterOrder = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(afterOrder.getDelayReason()).isEqualTo("DISPATCH_OFFER_TIMEOUT");

        // Async worker should pick up the committed re-queue job and offer to rider2
        long deadline = System.currentTimeMillis() + 4000;
        boolean offeredToRider2 = false;
        while (System.currentTimeMillis() < deadline) {
            var offers = offerRepository.findActiveOffersForRider(rider2.getId(), Instant.now());
            if (offers.stream().anyMatch(o -> o.getOrderId().equals(order.getId()))) {
                offeredToRider2 = true;
                break;
            }
            Thread.sleep(80);
        }
        assertThat(offeredToRider2).isTrue();
    }

    @Test
    void burstReadyOrders_reservePendingSlotsAndSpreadAcrossRiders() throws Exception {
        Fixture f = createBaseFixture(26.9124, 75.7873);
        RiderEntity rider1 = createRider(1, 26.9125, 75.7874); // nearest, capacity 1
        RiderEntity rider2 = createRider(1, 26.9135, 75.7884); // second nearest, capacity 1
        OrderEntity order1 = createReadyOrder(f.customer(), f.restaurant());
        OrderEntity order2 = createReadyOrder(f.customer(), f.restaurant());

        Instant now = Instant.now();
        // Mark two jobs PROCESSING and execute them concurrently
        DispatchJobEntity job1 = new DispatchJobEntity(UUID.randomUUID(), order1.getId(), now);
        job1.setStatus(DispatchJobStatus.PROCESSING);
        DispatchJobEntity job2 = new DispatchJobEntity(UUID.randomUUID(), order2.getId(), now);
        job2.setStatus(DispatchJobStatus.PROCESSING);
        dispatchJobRepository.saveAndFlush(job1);
        dispatchJobRepository.saveAndFlush(job2);

        dispatchService.processClaimedJob(job1.getId());
        dispatchService.processClaimedJob(job2.getId());

        long r1Pending = offerRepository.countActivePendingOffersForRider(rider1.getId(), Instant.now());
        long r2Pending = offerRepository.countActivePendingOffersForRider(rider2.getId(), Instant.now());
        assertThat(r1Pending).isEqualTo(1);
        assertThat(r2Pending).isEqualTo(1);
    }

    @Autowired DispatchJobRepository dispatchJobRepository;
}
