package com.pulseweaver.bot;

import java.util.Map;

public interface BotAgentBridge {
    void handleCardAction(Map<String, Object> value, String messageId, String chatId);
    void handleUserMessage(String text, String parentMsgId, String messageId, String chatId);
}
