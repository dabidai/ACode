package com.acode.context;

import com.acode.conversation.Conversation;
import com.acode.tool.Tool;
import com.acode.tool.ToolSchemaConverter;
import java.util.List;

/** Same character heuristic as message accounting, not a model tokenizer. */
public final class RequestOverheadEstimator {
    private RequestOverheadEstimator() {}
    public static int estimate(List<Tool> tools, String catalog) {
        return Conversation.estimateTokens(ToolSchemaConverter.toAnthropicTools(tools).toString())
                + Conversation.estimateTokens(catalog);
    }
}
