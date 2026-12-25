-keep class com.ngrok.** { *; }
-keep class dev.pocket.agent.DevBridgeService { *; }

-keep class dev.pocket.agent.DevMcpServer { *; }
-keep class dev.pocket.agent.DevHistory { *; }
# Development Settings instrumentation resolves the encrypted store by reflection.
-keep class dev.pocket.agent.DevSecrets { *; }
-keep class dev.pocket.agent.DevToolsActivity { *; }
-keep class dev.pocket.agent.RemoteDisplayActivity { *; }
# Keep the narrow installed-dev instrumentation ABI; R8 otherwise inlines these
# methods into app callers before the separate test APK invokes them.
-keepclassmembers class dev.pocket.agent.AgentDisplayCoordinator {
    static boolean isRemoteDisplay(int);
    static android.content.ComponentName bootstrapActivity(android.content.Context, java.lang.String);
}
