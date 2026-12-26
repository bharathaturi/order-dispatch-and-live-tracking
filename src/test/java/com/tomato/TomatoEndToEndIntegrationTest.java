package com.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.dispatch.DispatchOfferEntity;
import com.tomato.dispatch.DispatchOfferRepository;
import com.tomato.dispatch.DispatchOfferStatus;
import com.tomato.dispatch.DispatchService;
import com.tomato.location.RiderLocationService;
import com.tomato.order.OrderEntity;
import com.tomato.order.OrderRepository;
import com.tomato.payment.PaymentSignatureVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TomatoEndToEndIntegrationTest {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired RiderRepository riderRepository;
    @Autowired OrderRepository orderRepository;
    @Autowired DispatchOfferRepository offerRepository;
    @Autowired DispatchService dispatchService;
    @Autowired RiderLocationService riderLocationService;

    private JsonNode createEvalActors(int riders, int restaurants, int customers, double lat, double lng, int capacity) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "riders", riders,
                "restaurants", restaurants,
                "customers", customers,
                "near", Map.of("lat", lat, "lng", lng),
                "rider_capacity", capacity
        ));
        MvcResult res = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders.length()").value(riders))
                .andExpect(jsonPath("$.restaurants.length()").value(restaurants))
                .andExpect(jsonPath("$.customers.length()").value(customers))
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private JsonNode createOrder(String customerToken, String restaurantId, String idempotencyKey, double total) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "restaurant_id", restaurantId,
                "total", total,
                "items", new Object[]{Map.of("name", "Margherita Pizza", "quantity", 1, "unit_price", total)}
        ));
        MvcResult res = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().is2xxSuccessful())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private void sendSignedPaymentWebhook(String eventId, String orderId, double amount) throws Exception {
        String raw = objectMapper.writeValueAsString(Map.of(
                "id", eventId,
                "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", amount)
        ));
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = PaymentSignatureVerifier.computeHmacHex(WEBHOOK_SECRET, ts, raw.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=" + sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true));
    }

    private JsonNode awaitFirstOfferForRider(String riderId, String riderToken, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            MvcResult res = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode offers = objectMapper.readTree(res.getResponse().getContentAsString()).path("offers");
            if (offers.isArray() && !offers.isEmpty()) {
                return offers.get(0);
            }
            Thread.sleep(80);
        }
        return null;
    }

    @Test
    void fullOrderLifecycle_paymentGating_idempotency_dispatch_and_aiSupport() throws Exception {
        // 1. Unauthenticated request returns consistent error envelope
        mockMvc.perform(get("/api/orders/" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.error.status").value(401));

        // 2. Provision actors via exact eval hook
        JsonNode actors = createEvalActors(2, 1, 2, 12.9716, 77.5946, 2);
        String custToken = actors.path("customers").get(0).path("token").asText();
        String otherCustToken = actors.path("customers").get(1).path("token").asText();
        String restId = actors.path("restaurants").get(0).path("id").asText();
        String restToken = actors.path("restaurants").get(0).path("token").asText();
        String rider1Id = actors.path("riders").get(0).path("id").asText();
        String rider1Token = actors.path("riders").get(0).path("token").asText();
        String rider2Id = actors.path("riders").get(1).path("id").asText();
        String rider2Token = actors.path("riders").get(1).path("token").asText();

        // Position rider 1 very close to restaurant, rider 2 farther away
        mockMvc.perform(post("/api/riders/" + rider1Id + "/location")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9717,\"lng\":77.5947}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(true));

        mockMvc.perform(post("/api/riders/" + rider2Id + "/location")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider2Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9850,\"lng\":77.6050}"))
                .andExpect(status().isOk());

        // 3. Idempotency-Key required
        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"restaurant_id\":\"" + restId + "\",\"total\":250.00}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("MISSING_HEADER"));

        // 4. Create order idempotently
        JsonNode order1 = createOrder(custToken, restId, "idem-e2e-001", 349.50);
        String orderId = order1.path("id").asText();
        assertThat(order1.path("status").asText()).isEqualTo("PLACED");
        assertThat(order1.path("total").asDouble()).isEqualTo(349.50);

        // Same key + same payload replays exact same order
        JsonNode replay = createOrder(custToken, restId, "idem-e2e-001", 349.50);
        assertThat(replay.path("id").asText()).isEqualTo(orderId);

        // Same key + different payload rejected with 409
        mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                        .header("Idempotency-Key", "idem-e2e-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"restaurant_id\":\"" + restId + "\",\"total\":999.00}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_KEY_REUSED"));

        // 5. Other customer cannot view order (403)
        mockMvc.perform(get("/api/orders/" + orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherCustToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        // 6. Payment gating: cannot ACCEPT before payment succeeds
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_REQUIRED"));

        // AI support classifies PAYMENT_PENDING from real tool call
        mockMvc.perform(post("/api/support/ask")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Why is my order delayed?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.delay_reason").value("PAYMENT_PENDING"))
                .andExpect(jsonPath("$.tool_calls").isNotEmpty());

        // 7. Invalid webhook signature rejected with 401
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":349.50}}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));

        // 8. Valid signed webhook marks payment succeeded; duplicate replay is idempotent
        String evtId = "evt_" + UUID.randomUUID();
        sendSignedPaymentWebhook(evtId, orderId, 349.50);
        String dupBody = objectMapper.writeValueAsString(Map.of(
                "id", evtId,
                "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", 349.50)
        ));
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = PaymentSignatureVerifier.computeHmacHex(WEBHOOK_SECRET, ts, dupBody.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=" + sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(dupBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));

        // 9. Illegal state transition rejected (PLACED -> READY skips ACCEPTED)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVALID_STATUS_TRANSITION"));

        // 10. Transition PLACED -> ACCEPTED -> READY (enqueues async dispatch!)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        // 11. Nearest rider (rider1) receives the offer asynchronously
        JsonNode offer = awaitFirstOfferForRider(rider1Id, rider1Token, 4000);
        assertThat(offer).isNotNull();
        assertThat(offer.path("order_id").asText()).isEqualTo(orderId);
        String offerId = offer.path("offer_id").asText();

        // 12. Rider 1 accepts -> activeLoad becomes 1
        mockMvc.perform(post("/api/riders/" + rider1Id + "/offers/" + offerId + "/accept")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.rider_active_load").value(1));

        // 13. SSE tracking endpoint streams initial snapshot event with ETA
        MvcResult sse = mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .param("token", custToken)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        assertThat(sse.getResponse().getContentAsString()).contains("snapshot");
        assertThat(sse.getResponse().getContentAsString()).contains(orderId);

        // 14. Rider picks up & delivers -> activeLoad released back to 0
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        mockMvc.perform(post("/api/support/ask")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"))
                .andExpect(jsonPath("$.eta_seconds").isNumber());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        // Delivered is terminal
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isConflict());

        RiderEntity r1After = riderRepository.findById(UUID.fromString(rider1Id)).orElseThrow();
        assertThat(r1After.getActiveLoad()).isZero();
    }

    @Test
    void offerExpiryMovesToNextNearestRider_and_silentRiderGoesOffline() throws Exception {
        // Use isolated coordinates far from other tests (e.g. Pune vs Bengaluru) so only these 2 riders are in radius
        JsonNode actors = createEvalActors(2, 1, 1, 18.5204, 73.8567, 1);
        String custToken = actors.path("customers").get(0).path("token").asText();
        String restId = actors.path("restaurants").get(0).path("id").asText();
        String restToken = actors.path("restaurants").get(0).path("token").asText();
        String nearRiderId = actors.path("riders").get(0).path("id").asText();
        String nearRiderToken = actors.path("riders").get(0).path("token").asText();
        String farRiderId = actors.path("riders").get(1).path("id").asText();
        String farRiderToken = actors.path("riders").get(1).path("token").asText();

        mockMvc.perform(post("/api/riders/" + nearRiderId + "/location")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + nearRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5205,\"lng\":73.8568}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/riders/" + farRiderId + "/location")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + farRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":18.5320,\"lng\":73.8650}"))
                .andExpect(status().isOk());

        JsonNode order = createOrder(custToken, restId, "idem-expiry-001", 199.00);
        String orderId = order.path("id").asText();
        sendSignedPaymentWebhook("evt_exp_" + UUID.randomUUID(), orderId, 199.00);

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk());

        // First offer goes to nearest rider
        JsonNode firstOffer = awaitFirstOfferForRider(nearRiderId, nearRiderToken, 4000);
        assertThat(firstOffer).isNotNull();
        UUID firstOfferId = UUID.fromString(firstOffer.path("offer_id").asText());

        // Force offer past its 30s timeout and run expiry sweep
        DispatchOfferEntity offerEntity = offerRepository.findById(firstOfferId).orElseThrow();
        offerRepository.delete(offerEntity);
        offerRepository.saveAndFlush(new DispatchOfferEntity(
                firstOfferId, offerEntity.getOrderId(), offerEntity.getRiderId(),
                offerEntity.getDistanceMeters(), offerEntity.getRoundNumber(),
                Instant.now().minusSeconds(35), Instant.now().minusSeconds(5)
        ));

        int expired = dispatchService.expireOverdueOffers();
        assertThat(expired).isGreaterThanOrEqualTo(1);

        // Next nearest rider should automatically receive the order
        JsonNode secondOffer = awaitFirstOfferForRider(farRiderId, farRiderToken, 4000);
        assertThat(secondOffer).isNotNull();
        assertThat(secondOffer.path("order_id").asText()).isEqualTo(orderId);

        // Confirm AI support reports DISPATCH_OFFER_TIMEOUT delay reason
        mockMvc.perform(post("/api/support/ask")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Why is my order late?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_reason").value("DISPATCH_OFFER_TIMEOUT"));

        // Verify silent rider (>60s) goes offline on sweep
        RiderEntity staleRider = riderRepository.findById(UUID.fromString(nearRiderId)).orElseThrow();
        staleRider.setLastSeenAt(Instant.now().minusSeconds(75));
        riderRepository.saveAndFlush(staleRider);

        riderLocationService.sweepSilentRidersOffline();
        assertThat(riderRepository.findById(UUID.fromString(nearRiderId)).orElseThrow().isOnline()).isFalse();

        // Verify OpenAPI JSON spec serves cleanly
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("Tomato Order Dispatch & Live Tracking API"));
    }

    @Test
    void restaurantPrepDelayClassification_detectedProperly() throws Exception {
        JsonNode actors = createEvalActors(0, 1, 1, 13.0827, 80.2707, 1);
        String custToken = actors.path("customers").get(0).path("token").asText();
        String restId = actors.path("restaurants").get(0).path("id").asText();
        String restToken = actors.path("restaurants").get(0).path("token").asText();

        JsonNode order = createOrder(custToken, restId, "idem-prep-001", 420.00);
        UUID orderId = UUID.fromString(order.path("id").asText());
        sendSignedPaymentWebhook("evt_prep_" + UUID.randomUUID(), orderId.toString(), 420.00);

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());

        // Simulate 25 minutes elapsed in ACCEPTED prep
        OrderEntity entity = orderRepository.findById(orderId).orElseThrow();
        entity.setAcceptedAt(Instant.now().minusSeconds(25 * 60));
        orderRepository.saveAndFlush(entity);

        mockMvc.perform(post("/api/support/ask")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Why is it late?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_reason").value("RESTAURANT_PREP_DELAY"));
    }

    @Test
    void staleWebhookTimestamp_rejected401_and_cancelledOrderRejectsPayment() throws Exception {
        JsonNode actors = createEvalActors(0, 1, 1, 23.0225, 72.5714, 1);
        String custToken = actors.path("customers").get(0).path("token").asText();
        String restId = actors.path("restaurants").get(0).path("id").asText();

        JsonNode order = createOrder(custToken, restId, "idem-replay-ts-001", 150.00);
        String orderId = order.path("id").asText();

        // Stale timestamp (10 minutes old > 300s tolerance) with VALID HMAC must still be rejected
        String raw = objectMapper.writeValueAsString(Map.of(
                "id", "evt_stale_" + UUID.randomUUID(),
                "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", 150.00)
        ));
        String oldTs = String.valueOf(Instant.now().minusSeconds(600).getEpochSecond());
        String oldSig = PaymentSignatureVerifier.computeHmacHex(WEBHOOK_SECRET, oldTs, raw.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + oldTs + ",v1=" + oldSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("SIGNATURE_EXPIRED"));

        // Cancel order while PLACED, then verify fresh payment.succeeded is rejected with 409 ORDER_CANCELLED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\",\"reason\":\"Changed mind\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        String raw2 = objectMapper.writeValueAsString(Map.of(
                "id", "evt_cancel_" + UUID.randomUUID(),
                "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", 150.00)
        ));
        String ts2 = String.valueOf(Instant.now().getEpochSecond());
        String sig2 = PaymentSignatureVerifier.computeHmacHex(WEBHOOK_SECRET, ts2, raw2.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts2 + ",v1=" + sig2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw2))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ORDER_CANCELLED"));
    }

    @Test
    void etaUpdatesSensibly_asRiderMovesCloserToDropoff() throws Exception {
        JsonNode actors = createEvalActors(1, 1, 1, 15.2993, 74.1240, 2);
        String custToken = actors.path("customers").get(0).path("token").asText();
        String restId = actors.path("restaurants").get(0).path("id").asText();
        String restToken = actors.path("restaurants").get(0).path("token").asText();
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":15.2994,\"lng\":74.1241}"))
                .andExpect(status().isOk());

        String body = objectMapper.writeValueAsString(Map.of(
                "restaurant_id", restId,
                "total", 210.00,
                "dropoff_lat", 15.3293,
                "dropoff_lng", 74.1240
        ));
        MvcResult cr = mockMvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken)
                        .header("Idempotency-Key", "idem-eta-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(cr.getResponse().getContentAsString()).path("id").asText();
        sendSignedPaymentWebhook("evt_eta_" + UUID.randomUUID(), orderId, 210.00);

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk());

        JsonNode offer = awaitFirstOfferForRider(riderId, riderToken, 4000);
        assertThat(offer).isNotNull();
        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offer.path("offer_id").asText() + "/accept")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk());

        long etaFar = objectMapper.readTree(mockMvc.perform(get("/api/orders/" + orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("eta_seconds").asLong();

        // Move rider much closer to dropoff (15.3293, 74.1240)
        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":15.3260,\"lng\":74.1240}"))
                .andExpect(status().isOk());

        long etaNear = objectMapper.readTree(mockMvc.perform(get("/api/orders/" + orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("eta_seconds").asLong();

        assertThat(etaNear).isLessThan(etaFar);
        assertThat(etaNear).isGreaterThan(0);

        // Move rider right onto dropoff -> ETA becomes 0
        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":15.3293,\"lng\":74.1240}"))
                .andExpect(status().isOk());

        long etaArrived = objectMapper.readTree(mockMvc.perform(get("/api/orders/" + orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + custToken))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("eta_seconds").asLong();
        assertThat(etaArrived).isZero();
    }
}
