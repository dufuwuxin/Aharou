package com.aharou.plugin.api;

/** SDK v1. Plugins are trusted code running with the host UID, not a sandbox. */
public interface AharouPlugin {
    @FunctionalInterface
    interface ProviderEventEmitter {
        void emit(String eventJson);
        default boolean isCancelled() { return false; }
    }
    default void onLoad(PluginHost host) throws Exception {
        // Optional lifecycle hook; plugins with no load work can keep the default.
    }
    default void onUnload() {
        // Optional lifecycle hook; plugins with no owned resources need no cleanup.
    }
    default String toolsJson() { return "[]"; }
    default String executeTool(String name, String argumentsJson, String contextJson) { return "null"; }
    /** JSON array of user-invoked slash commands: stable id, name, description. */
    default String commandsJson() { return "[]"; }
    /** Return the prompt text for a user-invoked command. This callback receives no active tool context. */
    default String executeCommand(String commandId, String arguments) { return ""; }
    /** JSON array of model providers: stable id, name, description, models, and supportsVision. */
    default String providersJson() { return "[]"; }
    /** Return one complete AIResponse JSON for a provider request. */
    default String completeProvider(String providerId, String requestJson, String contextJson) { throw new UnsupportedOperationException("Provider is not implemented"); }
    /** Emit JSON events (`text`, `reasoning`, `tool_call_declared`, `final`, or `error`); default adapts completeProvider. */
    default void streamProvider(String providerId, String requestJson, String contextJson, ProviderEventEmitter emitter) {
        emitter.emit("{\"type\":\"final\",\"response\":" + completeProvider(providerId, requestJson, contextJson) + "}");
    }
    /** JSON array of native session components for the supplied session/workspace context. */
    default String sessionComponentsJson(String contextJson) { return "[]"; }
    /** Return the updated component array after a user click; only the named declared action is dispatched. */
    default String executeSessionComponentAction(String componentId, String actionId, String contextJson) {
        throw new UnsupportedOperationException("Session component action is not implemented");
    }
    /** Current request injection as JSON; return it unchanged for passthrough. */
    default String onContext(String contextJson) { return contextJson; }
    default String onModelRequest(String requestJson) { return requestJson; }
    default String onModelEvent(String eventJson) { return eventJson; }
    default Object createView(Object androidContext) { return null; }
    /** JSON array of settings pages: objects with stable id, title, and optional description. */
    default String settingsPagesJson() { return "[]"; }
    /** Create a declared settings page view; the default page keeps the original v1 createView behavior. */
    default Object createSettingsPageView(String pageId, Object androidContext) {
        return "default".equals(pageId) ? createView(androidContext) : null;
    }
}
