-keep class com.ngrok.** { *; }
-keep class dev.pocket.agent.DevBridgeService { *; }

-keep class dev.pocket.agent.DevMcpServer { *; }
-keep class dev.pocket.agent.DevHistory { *; }
# Development Settings instrumentation resolves the encrypted store by reflection.
-keep class dev.pocket.agent.DevSecrets { *; }
-keep class dev.pocket.agent.DevToolsActivity { *; }
-keep class dev.pocket.agent.RemoteDisplayActivity { *; }
