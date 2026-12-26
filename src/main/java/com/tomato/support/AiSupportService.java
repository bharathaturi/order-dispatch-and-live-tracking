package com.tomato.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.auth.UserPrincipal;
import com.tomato.common.ApiException;
import com.tomato.config.AppProperties;
import com.tomato.dispatch.DispatchOfferEntity;
import com.tomato.dispatch.DispatchOfferRepository;
import com.tomato.order.EtaCalculator;
import com.tomato.order.OrderEntity;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Grounded AI Support orchestrator.
 * - Uses an OpenAI-compatible function/tool-calling loop when AI_API_KEY is configured.
 * - Uses the exact same live-DB tool layer in deterministic mode when no external API key is present.
 * - Never invents an order status, ETA, or rider location: every claim comes from real tool calls.
 */
@Service
public class AiSupportService {
    private static final Logger log = LoggerFactory.getLogger(AiSupportService.class);
    private static final List<OrderStatus> ACTIVE_STATUSES =
            List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.PICKED_UP);

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderService orderService;
    private final EtaCalculator etaCalculator;
    private final DelayClassifier delayClassifier;
    private final SupportTools supportTools;
    private final SupportLogRepository supportLogRepository;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public AiSupportService(OrderRepository orderRepository,
                            RiderRepository riderRepository,
                            DispatchOfferRepository offerRepository,
                            OrderService orderService,
                            EtaCalculator etaCalculator,
                            DelayClassifier delayClassifier,
                            SupportTools supportTools,
                            SupportLogRepository supportLogRepository,
                            AppProperties properties,
                            ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.orderService = orderService;
        this.etaCalculator = etaCalculator;
        this.delayClassifier = delayClassifier;
        this.supportTools = supportTools;
        this.supportLogRepository = supportLogRepository;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(3, properties.ai().timeoutSeconds())))
                .build();
    }

    @Transactional
    public SupportDtos.AskSupportResponse ask(UserPrincipal principal, SupportDtos.AskSupportRequest req) {
        OrderEntity order = orderRepository.findById(req.orderId())
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + req.orderId()));
        orderService.assertCanViewOrder(principal, order);

        RiderEntity rider = order.getAssignedRiderId() != null
                ? riderRepository.findById(order.getAssignedRiderId()).orElse(null) : null;
        List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByOfferedAtAsc(order.getId());
        DelayClassifier.DelayClassification classification =
                delayClassifier.classify(order, rider, offers, Instant.now());

        // Persist latest delay reason classification for ops visibility
        String newReason = classification.reason() == DelayReason.NONE ? null : classification.reason().name();
        if (!java.util.Objects.equals(order.getDelayReason(), newReason)) {
            order.setDelayReason(newReason);
            orderRepository.save(order);
        }

        Long eta = etaCalculator.estimateEtaSeconds(order, rider);

        boolean useLlm = properties.ai().enabled()
                && properties.ai().apiKey() != null
                && !properties.ai().apiKey().isBlank();

        if (useLlm) {
            try {
                LlmResult llmResult = runLlmToolCallingLoop(order.getId(), req.question());
                persistSupportLog(principal, order, req.question(), llmResult.answer(),
                        classification.reason(), "llm_tool_calling", llmResult.toolCalls());
                return new SupportDtos.AskSupportResponse(
                        llmResult.answer(),
                        order.getId(),
                        order.getStatus().name(),
                        order.getPaymentStatus().name(),
                        eta,
                        classification.reason(),
                        classification.severity(),
                        classification.explanation(),
                        "llm_tool_calling",
                        llmResult.toolCalls()
                );
            } catch (Exception ex) {
                log.warn("LLM tool-calling failed, falling back to deterministic tool calling: {}", ex.getMessage());
            }
        }

        List<SupportDtos.ToolCallTrace> traces = runDeterministicTools(order.getId(), req.question());
        String groundedAnswer = buildGroundedAnswer(order, rider, eta, classification, traces, req.question());
        persistSupportLog(principal, order, req.question(), groundedAnswer,
                classification.reason(), "deterministic_tool_calling", traces);

        return new SupportDtos.AskSupportResponse(
                groundedAnswer,
                order.getId(),
                order.getStatus().name(),
                order.getPaymentStatus().name(),
                eta,
                classification.reason(),
                classification.severity(),
                classification.explanation(),
                "deterministic_tool_calling",
                traces
        );
    }

    @Transactional(readOnly = true)
    public List<SupportLogEntity> getOrderSupportHistory(UserPrincipal principal, UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        orderService.assertCanViewOrder(principal, order);
        return supportLogRepository.findByOrderIdOrderByCreatedAtDesc(orderId);
    }

    private void persistSupportLog(UserPrincipal principal, OrderEntity order, String question, String answer,
                                   DelayReason delayReason, String mode, List<SupportDtos.ToolCallTrace> traces) {
        try {
            String toolJson = objectMapper.writeValueAsString(traces);
            supportLogRepository.save(new SupportLogEntity(
                    UUID.randomUUID(),
                    order.getId(),
                    principal.userId(),
                    principal.role().name(),
                    question.trim(),
                    answer,
                    order.getStatus().name(),
                    delayReason.name(),
                    mode,
                    toolJson,
                    Instant.now()
            ));
        } catch (Exception ex) {
            log.warn("Failed to persist support audit log for order {}: {}", order.getId(), ex.getMessage());
        }
    }

    @Transactional(readOnly = true)
    public SupportDtos.OpsDelaySummaryResponse getOpsDelays() {
        List<OrderEntity> active = orderRepository.findByStatusInOrderByCreatedAtAsc(ACTIVE_STATUSES);
        Instant now = Instant.now();
        Map<String, Long> counts = new LinkedHashMap<>();
        List<SupportDtos.DelayedOrderEntry> delayed = new ArrayList<>();

        for (OrderEntity order : active) {
            RiderEntity rider = order.getAssignedRiderId() != null
                    ? riderRepository.findById(order.getAssignedRiderId()).orElse(null) : null;
            List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByOfferedAtAsc(order.getId());
            DelayClassifier.DelayClassification c = delayClassifier.classify(order, rider, offers, now);
            if (c.reason() != DelayReason.NONE) {
                counts.merge(c.reason().name(), 1L, Long::sum);
                delayed.add(new SupportDtos.DelayedOrderEntry(
                        order.getId(), order.getStatus().name(), c.reason(), c.severity(), c.explanation(), c.evidence()
                ));
            }
        }

        return new SupportDtos.OpsDelaySummaryResponse(active.size(), delayed.size(), counts, delayed);
    }

    private List<SupportDtos.ToolCallTrace> runDeterministicTools(UUID orderId, String question) {
        String q = question.toLowerCase(Locale.ROOT);
        List<String> planned = new ArrayList<>();
        planned.add("get_order_status");
        planned.add("get_delivery_tracking");
        if (q.contains("late") || q.contains("delay") || q.contains("why") || q.contains("slow")
                || q.contains("stuck") || q.contains("rider") || q.contains("offer") || q.contains("dispatch")) {
            planned.add("get_dispatch_history");
        }
        if (q.contains("why") || q.contains("when") || q.contains("history") || q.contains("timeline") || q.contains("long")) {
            planned.add("get_order_timeline");
        }

        List<SupportDtos.ToolCallTrace> traces = new ArrayList<>();
        Map<String, Object> args = Map.of("order_id", orderId.toString());
        for (String tool : planned) {
            traces.add(new SupportDtos.ToolCallTrace(tool, args, supportTools.executeTool(tool, orderId)));
        }
        return traces;
    }

    private String buildGroundedAnswer(OrderEntity order, RiderEntity rider, Long etaSeconds,
                                       DelayClassifier.DelayClassification classification,
                                       List<SupportDtos.ToolCallTrace> traces, String question) {
        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(order.getId())
                .append(" is currently ").append(order.getStatus().name())
                .append(" (payment status: ").append(order.getPaymentStatus().name()).append(").");

        if (rider != null) {
            sb.append(" Assigned rider: ").append(rider.getId())
                    .append(" (").append(rider.isOnline() ? "online" : "offline");
            if (rider.getLastLat() != null && rider.getLastLng() != null) {
                sb.append(String.format(Locale.ROOT, ", last location: %.5f, %.5f", rider.getLastLat(), rider.getLastLng()));
            }
            sb.append(").");
        } else if (!order.getStatus().isTerminal()) {
            sb.append(" No rider is assigned yet.");
        }

        if (etaSeconds != null && etaSeconds > 0 && !order.getStatus().isTerminal()) {
            long mins = Math.max(1, Math.round(etaSeconds / 60.0));
            sb.append(" Estimated ETA: ~").append(mins).append(" min (").append(etaSeconds).append("s).");
        }

        if (classification.reason() != DelayReason.NONE) {
            sb.append(" Delay classification: ").append(classification.reason().name())
                    .append(" — ").append(classification.explanation());
        } else if (question.toLowerCase(Locale.ROOT).contains("late") || question.toLowerCase(Locale.ROOT).contains("delay")) {
            sb.append(" No delay detected: ").append(classification.explanation());
        }
        return sb.toString();
    }

    private record LlmResult(String answer, List<SupportDtos.ToolCallTrace> toolCalls) {}

    private LlmResult runLlmToolCallingLoop(UUID orderId, String question) throws Exception {
        String baseUrl = properties.ai().baseUrl().replaceAll("/+$", "");
        URI uri = URI.create(baseUrl + "/chat/completions");

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of(
                "role", "system",
                "content", "You are Tomato's customer support assistant. You MUST call the provided tools to look up real order data "
                        + "before answering. Report the exact order status, payment status, rider location, ETA, and delay reason from "
                        + "the tool results. Never invent or guess any status, ETA, or location."
        ));
        messages.add(Map.of(
                "role", "user",
                "content", "Order ID: " + orderId + "\nCustomer question: " + question
        ));

        List<Map<String, Object>> tools = toolDefinitions();
        List<SupportDtos.ToolCallTrace> traces = new ArrayList<>();

        for (int round = 0; round < 4; round++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", properties.ai().model());
            body.put("temperature", 0.0);
            body.put("messages", messages);
            body.put("tools", tools);
            body.put("tool_choice", round == 0 ? "required" : "auto");

            HttpRequest request = HttpRequest.newBuilder(uri)
                    .header("Authorization", "Bearer " + properties.ai().apiKey())
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(Math.max(5, properties.ai().timeoutSeconds())))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("LLM API returned HTTP " + response.statusCode());
            }

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode msg = root.path("choices").path(0).path("message");
            JsonNode toolCallsNode = msg.path("tool_calls");

            if (toolCallsNode.isArray() && !toolCallsNode.isEmpty()) {
                messages.add(objectMapper.convertValue(msg, new TypeReference<Map<String, Object>>() {}));
                for (JsonNode tc : toolCallsNode) {
                    String callId = tc.path("id").asText();
                    String fnName = tc.path("function").path("name").asText();
                    String fnArgsRaw = tc.path("function").path("arguments").asText("{}");
                    JsonNode fnArgs = objectMapper.readTree(fnArgsRaw);
                    UUID targetOrderId = orderId;
                    if (fnArgs.has("order_id") && !fnArgs.get("order_id").asText().isBlank()) {
                        // Lock scope strictly to the authorized orderId to prevent prompt-injection IDOR
                        targetOrderId = orderId;
                    }
                    Map<String, Object> toolResult = supportTools.executeTool(fnName, targetOrderId);
                    traces.add(new SupportDtos.ToolCallTrace(
                            fnName, Map.of("order_id", targetOrderId.toString()), toolResult));
                    messages.add(Map.of(
                            "role", "tool",
                            "tool_call_id", callId,
                            "content", objectMapper.writeValueAsString(toolResult)
                    ));
                }
                continue;
            }

            String content = msg.path("content").asText("").trim();
            if (!content.isEmpty() && !traces.isEmpty()) {
                return new LlmResult(content, traces);
            }
            if (traces.isEmpty()) {
                // Guarantee tool grounding even if model ignored tool_choice
                throw new IllegalStateException("LLM responded without invoking required data tools");
            }
        }
        throw new IllegalStateException("LLM tool-calling loop exceeded max iterations");
    }

    private List<Map<String, Object>> toolDefinitions() {
        List<String[]> specs = List.of(
                new String[]{"get_order_status", "Fetch exact current status, payment_status, total, and assigned_rider_id for an order."},
                new String[]{"get_delivery_tracking", "Fetch live rider coordinates, online state, distance remaining, and ETA seconds."},
                new String[]{"get_dispatch_history", "Fetch dispatch offer counts, timeouts, declines, and classified delay reason."},
                new String[]{"get_order_timeline", "Fetch full chronological order status transition history."}
        );
        List<Map<String, Object>> defs = new ArrayList<>();
        for (String[] s : specs) {
            defs.add(Map.of(
                    "type", "function",
                    "function", Map.of(
                            "name", s[0],
                            "description", s[1],
                            "parameters", Map.of(
                                    "type", "object",
                                    "properties", Map.of(
                                            "order_id", Map.of("type", "string", "description", "UUID of the order")
                                    ),
                                    "required", List.of("order_id")
                            )
                    )
            ));
        }
        return defs;
    }
}
