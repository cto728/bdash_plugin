package com.bdash.telemetry;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

/**
 * Configuration for the BDash telemetry plugin. Users can toggle
 * telemetry events and provide their personal webhook token. The
 * token is appended as a query parameter to every webhook request.
 */
@ConfigGroup("bdashtelemetry")
public interface BDashTelemetryConfig extends Config
{
    @ConfigItem(
        keyName = "enabled",
        name = "Enable telemetry",
        description = "Toggle sending login/logout, bank snapshots, membership days and tasks"
    )
    default boolean enabled() { return true; }

    @ConfigItem(
        keyName = "bankSnapshotsEnabled",
        name = "Bank snapshots",
        description = "Send bank wealth snapshot when the bank opens"
    )
    default boolean bankSnapshotsEnabled() { return true; }

    @ConfigItem(
        keyName = "sendTestOnSave",
        name = "Send test on save",
        description = "When config changes, send a test login payload"
    )
    default boolean sendTestOnSave() { return true; }

    @ConfigItem(
        keyName = "token",
        name = "Webhook token",
        description = "Paste your BDash webhook token here. It will be appended to all requests."
    )
    default String token() { return ""; }
}