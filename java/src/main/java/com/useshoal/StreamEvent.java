package com.useshoal;

import java.util.Map;

/**
 * One piece of a live run ({@link Run#stream}). type "text": a piece of the reply as the model writes it ({@code
 * text}). type "step": a whole step, as {@link Run#events} gives it ({@code step}). The main agent's thread is
 * "main"; a helper's is its id.
 */
public record StreamEvent(String type, String thread, String text, Map<String, Object> step) {
    public boolean isText() {
        return "text".equals(type);
    }
}
