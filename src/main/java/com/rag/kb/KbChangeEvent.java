package com.rag.kb;

/** MQ 消息体：知识文档变更事件 */
public record KbChangeEvent(String docId, String event) {
    public static final String EVENT_UPDATE = "UPDATE";
    public static final String EVENT_DELETE = "DELETE";
}