package com.pulseweaver.bot;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.lark.oapi.Client;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.event.cardcallback.P2CardActionTriggerHandler;
import com.lark.oapi.event.cardcallback.model.CallBackToast;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerResponse;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageReqBody;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import com.pulseweaver.common.Json;
import com.pulseweaver.service.SettingsService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class FeishuService {
    private final SettingsService settings;
    private final ObjectProvider<BotAgentBridge> bridgeProvider;
    private final Executor virtualExecutor;

    private final Cache<String, Boolean> eventDedup = Caffeine.newBuilder().expireAfterWrite(15, TimeUnit.MINUTES).maximumSize(50_000).build();
    private volatile Client apiClient;
    private volatile String apiClientAppId = "";
    private volatile com.lark.oapi.ws.Client wsClient;
    private volatile String wsStatus = "STOPPED";
    private volatile String lastError = "";
    private volatile long lastStartedAt = 0L;

    public record SendResult(boolean ok, String platformMsgId, String error, long durationMs, int statusCode) {}

    public FeishuService(SettingsService settings, ObjectProvider<BotAgentBridge> bridgeProvider, Executor virtualExecutor) {
        this.settings = settings;
        this.bridgeProvider = bridgeProvider;
        this.virtualExecutor = virtualExecutor;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        virtualExecutor.execute(this::reloadWebSocket);
    }

    public synchronized void reloadWebSocket() {
        closeWebSocket();
        Map<String, Object> cfg = settings.getChannelConfig();
        if (!Json.bool(cfg.get("enabled"), false)) {
            wsStatus = "STOPPED";
            return;
        }
        String appId = Json.str(cfg.get("appId"), "");
        String appSecret = Json.str(cfg.get("appSecret"), "");
        if (appId.isBlank() || appSecret.isBlank()) {
            wsStatus = "ERROR";
            lastError = "未配置飞书 App ID / App Secret";
            return;
        }
        try {
            wsStatus = "STARTING";
            lastError = "";
            EventDispatcher dispatcher = EventDispatcher.newBuilder(
                            Json.str(cfg.get("encryptKey"), ""), Json.str(cfg.get("verificationToken"), ""))
                    .onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
                        @Override
                        public void handle(P2MessageReceiveV1 event) {
                            onMessageReceive(event);
                        }
                    })
                    .onP2CardActionTrigger(new P2CardActionTriggerHandler() {
                        @Override
                        public P2CardActionTriggerResponse handle(P2CardActionTrigger event) {
                            return onCardAction(event);
                        }
                    })
                    .build();

            com.lark.oapi.ws.Client client = new com.lark.oapi.ws.Client.Builder(appId, appSecret)
                    .eventHandler(dispatcher)
                    .autoReconnect(true)
                    .build();
            this.wsClient = client;
            lastStartedAt = System.currentTimeMillis();
            Thread starter = new Thread(() -> {
                try {
                    client.start();
                } catch (Exception e) {
                    lastError = "WebSocket 退出: " + e.getMessage();
                    if (this.wsClient == client) wsStatus = "ERROR";
                }
            }, "feishu-ws-longconn");
            starter.setDaemon(true);
            starter.start();
            virtualExecutor.execute(() -> {
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                if (this.wsClient == client && wsStatus.equals("STARTING")) wsStatus = "RUNNING";
            });
        } catch (Exception e) {
            wsStatus = "ERROR";
            lastError = e.getMessage();
        }
    }

    public synchronized void closeWebSocket() {
        if (wsClient != null) {
            try { wsClient.close(); } catch (Exception ignored) {}
            wsClient = null;
        }
        wsStatus = "STOPPED";
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new HashMap<>();
        m.put("wsStatus", wsStatus);
        m.put("lastError", lastError);
        m.put("lastStartedAt", lastStartedAt == 0 ? null : lastStartedAt);
        m.put("enabled", Json.bool(settings.getChannelConfig().get("enabled"), false));
        return m;
    }

    private Client getApiClient() {
        Map<String, Object> cfg = settings.getChannelConfig();
        String appId = Json.str(cfg.get("appId"), "");
        String appSecret = Json.str(cfg.get("appSecret"), "");
        if (appId.isBlank() || appSecret.isBlank()) throw new IllegalStateException("飞书凭证未配置");
        if (apiClient == null || !apiClientAppId.equals(appId)) {
            synchronized (this) {
                apiClient = Client.newBuilder(appId, appSecret).build();
                apiClientAppId = appId;
            }
        }
        return apiClient;
    }

    public static String receiveIdTypeOf(String targetId) {
        if (targetId == null) return "chat_id";
        String t = targetId.trim();
        if (t.startsWith("open:")) return "open_id";
        if (t.startsWith("chat:")) return "chat_id";
        if (t.startsWith("ou_")) return "open_id";
        if (t.startsWith("on_")) return "union_id";
        return "chat_id";
    }

    private String cleanTarget(String targetId) {
        if (targetId == null) return "";
        String t = targetId.trim();
        if (t.startsWith("open:") || t.startsWith("chat:")) return t.substring(t.indexOf(':') + 1);
        return t;
    }

    public SendResult sendCard(String channel, String targetId, Map<String, Object> card) {
        long start = System.currentTimeMillis();
        if (channel == null || channel.equalsIgnoreCase("MOCK") || targetId == null || targetId.startsWith("mock")) {
            return new SendResult(true, "mock_msg_" + UUID.randomUUID().toString().replace("-", ""), null, System.currentTimeMillis() - start, 0);
        }
        if (channel.equalsIgnoreCase("WEBHOOK")) {
            try {
                String url = targetId.startsWith("http") ? targetId : "";
                if (url.isBlank()) return new SendResult(false, null, "WEBHOOK targetId 必须是完整机器人 Webhook URL", 0, 400);
                Map<String, Object> payload = Map.of("msg_type", "interactive", "card", card);
                HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(payload), StandardCharsets.UTF_8)).build();
                HttpResponse<String> resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
                boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300 && (resp.body().contains("\"code\":0") || resp.body().contains("StatusCode\":0"));
                return new SendResult(ok, ok ? "wh_" + UUID.randomUUID().toString().substring(0, 12) : null, ok ? null : resp.body(), System.currentTimeMillis() - start, resp.statusCode());
            } catch (Exception e) {
                return new SendResult(false, null, e.getMessage(), System.currentTimeMillis() - start, 0);
            }
        }

        try {
            Client client = getApiClient();
            String cleanTarget = cleanTarget(targetId);
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType(receiveIdTypeOf(targetId))
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(cleanTarget)
                            .msgType("interactive")
                            .content(Json.write(card))
                            .uuid("pw_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24))
                            .build())
                    .build();
            CreateMessageResp resp = client.im().v1().message().create(req);
            long elapsed = System.currentTimeMillis() - start;
            if (resp.success() && resp.getData() != null) {
                return new SendResult(true, resp.getData().getMessageId(), null, elapsed, resp.getCode());
            }
            return new SendResult(false, null, "飞书返回 code=" + resp.getCode() + " msg=" + resp.getMsg(), elapsed, resp.getCode());
        } catch (Exception e) {
            return new SendResult(false, null, e.getClass().getSimpleName() + ": " + e.getMessage(), System.currentTimeMillis() - start, -1);
        }
    }

    public void replyMarkdownCard(String messageId, String chatId, Map<String, Object> card) {
        try {
            if (messageId != null && !messageId.isBlank()) {
                ReplyMessageReq req = ReplyMessageReq.newBuilder().messageId(messageId)
                        .replyMessageReqBody(ReplyMessageReqBody.newBuilder().msgType("interactive").content(Json.write(card)).replyInThread(true).build())
                        .build();
                getApiClient().im().v1().message().reply(req);
            } else if (chatId != null && !chatId.isBlank()) {
                sendCard("FEISHU", chatId, card);
            }
        } catch (Exception e) {
            lastError = "回复飞书失败: " + e.getMessage();
        }
    }

    public void replyText(String messageId, String chatId, String text) {
        try {
            String body = Json.write(Map.of("text", text));
            if (messageId != null && !messageId.isBlank()) {
                ReplyMessageReq req = ReplyMessageReq.newBuilder().messageId(messageId)
                        .replyMessageReqBody(ReplyMessageReqBody.newBuilder().msgType("text").content(body).replyInThread(true).build()).build();
                getApiClient().im().v1().message().reply(req);
            } else if (chatId != null && !chatId.isBlank()) {
                CreateMessageReq req = CreateMessageReq.newBuilder().receiveIdType("chat_id")
                        .createMessageReqBody(CreateMessageReqBody.newBuilder().receiveId(chatId).msgType("text").content(body).build()).build();
                getApiClient().im().v1().message().create(req);
            }
        } catch (Exception e) {
            lastError = "回复飞书文本失败: " + e.getMessage();
        }
    }

    public Map<String, Object> testCredentials() {
        Map<String, Object> cfg = settings.getChannelConfig();
        String appId = Json.str(cfg.get("appId"), "");
        String appSecret = Json.str(cfg.get("appSecret"), "");
        Map<String, Object> out = new HashMap<>();
        out.put("ws", status());
        if (appId.isBlank() || appSecret.isBlank()) {
            out.put("ok", false);
            out.put("message", "App ID 或 App Secret 为空（当前本地 MOCK 推送可正常使用）");
            return out;
        }
        try {
            String base = Json.str(cfg.get("domain"), "https://open.feishu.cn").replaceAll("/+$", "");
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/open-apis/auth/v3/tenant_access_token/internal"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(Map.of("app_id", appId, "app_secret", appSecret)), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                    .send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Map<String, Object> body = Json.map(resp.body());
            boolean ok = Json.integer(body.get("code"), -1) == 0;
            out.put("ok", ok);
            out.put("message", ok ? "凭证有效，tenant_access_token 获取成功（有效期 " + body.get("expire") + "s）" : "飞书返回: " + body.get("msg"));
        } catch (Exception e) {
            out.put("ok", false);
            out.put("message", "连接飞书失败: " + e.getMessage());
        }
        return out;
    }

    private void onMessageReceive(P2MessageReceiveV1 event) {
        if (event == null || event.getEvent() == null || event.getEvent().getMessage() == null) return;
        String msgId = event.getEvent().getMessage().getMessageId();
        String headerEventId = event.getHeader() != null ? event.getHeader().getEventId() : msgId;
        if (eventDedup.asMap().putIfAbsent("msg:" + headerEventId, true) != null) return;
        if (event.getEvent().getSender() != null && "bot".equals(event.getEvent().getSender().getSenderType())) return;

        String msgType = event.getEvent().getMessage().getMessageType();
        String msgChatId = event.getEvent().getMessage().getChatId();
        if (msgType != null && !"text".equalsIgnoreCase(msgType)) {
            virtualExecutor.execute(() -> replyText(msgId, msgChatId, "目前仅支持文本消息与推送卡片按钮交互，请发送文字提问或直接点击卡片上的按钮。"));
            return;
        }
        String contentJson = event.getEvent().getMessage().getContent();
        String text = Json.str(Json.map(contentJson).get("text"), contentJson);
        String parent = event.getEvent().getMessage().getParentId();
        if (parent == null || parent.isBlank()) parent = event.getEvent().getMessage().getRootId();
        String chatId = event.getEvent().getMessage().getChatId();
        final String fParent = parent;
        virtualExecutor.execute(() -> {
            BotAgentBridge bridge = bridgeProvider.getIfAvailable();
            if (bridge != null) bridge.handleUserMessage(text, fParent, msgId, chatId);
        });
    }

    private P2CardActionTriggerResponse onCardAction(P2CardActionTrigger event) {
        P2CardActionTriggerResponse resp = new P2CardActionTriggerResponse();
        CallBackToast toast = new CallBackToast();
        toast.setType("info");
        toast.setContent("正在检索信源并分析…");
        resp.setToast(toast);

        if (event.getEvent() == null) return resp;
        String msgId = event.getEvent().getContext() != null ? event.getEvent().getContext().getOpenMessageId() : null;
        String chatId = event.getEvent().getContext() != null ? event.getEvent().getContext().getOpenChatId() : null;
        String dedupId = event.getHeader() != null && event.getHeader().getEventId() != null ? event.getHeader().getEventId() : (msgId + "_" + System.nanoTime());
        Map<String, Object> value = event.getEvent().getAction() != null ? event.getEvent().getAction().getValue() : Map.of();

        if (eventDedup.asMap().putIfAbsent("card:" + dedupId, true) != null) {
            toast.setContent("请求已受理，请勿重复点击");
            return resp;
        }
        String action = Json.str(value.get("action"), "ask");
        if (action.equals("noise") || action.equals("track")) {
            toast.setType("success");
            toast.setContent(action.equals("noise") ? "已标记为噪音，将降低同类推送权重" : "已加入追踪，后续进展将提高优先级");
        }
        virtualExecutor.execute(() -> {
            BotAgentBridge bridge = bridgeProvider.getIfAvailable();
            if (bridge != null) bridge.handleCardAction(value, msgId, chatId);
        });
        return resp;
    }
}
