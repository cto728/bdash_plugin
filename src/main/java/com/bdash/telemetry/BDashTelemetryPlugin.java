package com.bdash.telemetry;

import com.google.inject.Provides;
import javax.inject.Inject;

import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.WorldType;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.util.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lean telemetry plugin for BDash. Sends login/logout events, bank wealth
 * snapshots, membership day counts and plugin task updates to a single webhook
 * endpoint. Also sends periodic heartbeat events while logged in to keep bots
 * from being marked as unexpected offline during long stretches without other
 * telemetry.
 */
@PluginDescriptor(
    name = "\uD83D\uDD0D BDash Telemetry",
    description = "Send telemetry (login, bank, tasks, membership) to BDash",
    tags = {"telemetry", "bdash", "webhook"}
)
public class BDashTelemetryPlugin extends Plugin
{
    private static final Logger log = LoggerFactory.getLogger(BDashTelemetryPlugin.class);

    // Base webhook URL (without token).
    private static final String WEBHOOK_URL = "https://bdash.live/webhook";

    // Minimum ticks to wait after login before sending ON_LOGIN
    private static final int MAX_LOGIN_WAIT_TICKS = 8; // ~4.8s

    // Plugin task throttling
    private static final long PAB_TASK_MIN_INTERVAL_MS = 2000L;

    // Membership days throttling (~22h)
    private static final long MEMBERSHIP_MIN_INTERVAL_MS = 22L * 60L * 60L * 1000L;

    /**
     * Interval in milliseconds between heartbeat events.
     */
    private static final long HEARTBEAT_INTERVAL_MS = 120_000L;

    @Inject private Client client;
    @Inject private ClientThread clientThread;
    @Inject private BDashTelemetryConfig config;
    @Inject private WebhookClient webhook;
    @Inject private ItemManager itemManager;

    private boolean wasLoggedIn = false;
    private boolean pendingLoginSend = false;
    private int loginWaitTicks = 0;
    private long lastBankSnapshotMs = 0L;
    private long lastPabSentAt = 0L;
    private String lastPabTask = null;
    private Integer lastMembershipDays = null;
    private long lastMembershipSentAt = 0L;

    // Scheduled executor for periodic heartbeat events
    private ScheduledExecutorService heartbeatService;

    // Patterns for PAccountBuilder tasks
    private static final Pattern EXEC_TASK_RX =
        Pattern.compile("^PAccountBuilder:\\s*Executing\\s+task:\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAB_BREAK_RX =
        Pattern.compile("(?i)^PAccountBuilder:\\s*Taking\\s+a\\s+break\\b.*$");
    private static final Pattern PAB_STOPPED_RX =
        Pattern.compile("(?i)^PAccountBuilder:\\s*Stopped\\b");

    // Patterns for membership days text
    private static final Pattern MEMBERSHIP_RX_1 = Pattern.compile("(?i)(\\d+)\\s+days?\\s+of\\s+membership");
    private static final Pattern MEMBERSHIP_RX_2 = Pattern.compile("(?i)membership\\s*:\\s*(\\d+)\\s+days");
    private static final Pattern MEMBERSHIP_RX_3 = Pattern.compile("(?i)will\\s+expire\\s+in\\s*(\\d+)\\s+days");

    @Provides
    BDashTelemetryConfig provideConfig(ConfigManager configManager)
    {
        return configManager.getConfig(BDashTelemetryConfig.class);
    }

    // ---------------------- lifecycle ----------------------

    @Override
    protected void startUp() throws Exception
    {
        // Schedule heartbeat task if not already running
        heartbeatService = Executors.newSingleThreadScheduledExecutor();
        heartbeatService.scheduleAtFixedRate(() -> {
            try
            {
                // Only send heartbeat if plugin is enabled and we are currently logged in
                if (config.enabled() && wasLoggedIn)
                {
                    sendSimpleEvent("heartbeat");
                }
            }
            catch (Exception ex)
            {
                log.warn("Failed to send heartbeat: {}", ex.getMessage());
            }
        }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    protected void shutDown() throws Exception
    {
        // Cancel heartbeat task on shutdown
        if (heartbeatService != null)
        {
            heartbeatService.shutdownNow();
            heartbeatService = null;
        }
    }

    // ---------------------- event handlers ----------------------

    @Subscribe
    public void onGameStateChanged(GameStateChanged e)
    {
        if (!config.enabled()) return;
        final GameState state = e.getGameState();
        if (state == GameState.LOGGED_IN && !wasLoggedIn)
        {
            // Just logged in; defer sending until username is available on next ticks
            wasLoggedIn = true;
            pendingLoginSend = true;
            loginWaitTicks = MAX_LOGIN_WAIT_TICKS;
            return;
        }
        if (state == GameState.LOGIN_SCREEN && wasLoggedIn)
        {
            // Logged out
            wasLoggedIn = false;
            sendSimpleEvent("logout");
        }
    }

    @Subscribe
    public void onGameTick(GameTick t)
    {
        if (!config.enabled()) return;
        if (!pendingLoginSend) return;
        // Wait until username is available or ticks run out
        String n = safeName();
        if (n != null && !n.isBlank())
        {
            sendSimpleEvent("login");
            // If there is a remembered task, keep pill alive
            if (lastPabTask != null && !lastPabTask.isEmpty())
            {
                sendPab(lastPabTask, "running");
            }
            // Send membership flag on login
            sendMembershipFlag();
            pendingLoginSend = false;
            return;
        }
        if (--loginWaitTicks <= 0)
        {
            // Force send login even without username
            sendSimpleEvent("login");
            if (lastPabTask != null && !lastPabTask.isEmpty()) sendPab(lastPabTask, "running");
            sendMembershipFlag();
            pendingLoginSend = false;
        }
    }

    @Subscribe
    public void onWidgetLoaded(WidgetLoaded e)
    {
        if (!config.enabled()) return;
        // Bank snapshot
        if (config.bankSnapshotsEnabled() && e.getGroupId() == WidgetID.BANK_GROUP_ID)
        {
            long now = System.currentTimeMillis();
            if (now - lastBankSnapshotMs >= 10_000L)
            {
                lastBankSnapshotMs = now;
                ItemContainer bank = client.getItemContainer(InventoryID.BANK.getId());
                if (bank != null) sendBankSnapshot(safeNameOrUnknown(), bank);
            }
        }
        // Parse membership days from any loaded widget
        tryParseMembershipFromGroup(e.getGroupId());
    }

    @Subscribe
    public void onChatMessage(ChatMessage e)
    {
        final String raw = e.getMessage();
        final String line = sanitize(raw);
        if (line == null || line.isBlank()) return;
        // PAccountBuilder events
        // Stopped -> status red, keep last task
        if (PAB_STOPPED_RX.matcher(line).find())
        {
            sendPab(lastPabTask, "stopped");
            return;
        }
        // Break -> status amber, keep last task
        if (PAB_BREAK_RX.matcher(line).find())
        {
            sendPab(lastPabTask, "break");
            return;
        }
        // Executing task -> running
        Matcher m = EXEC_TASK_RX.matcher(line);
        if (m.find())
        {
            String task = m.group(1).trim();
            long now = System.currentTimeMillis();
            if (!task.equals(lastPabTask) || (now - lastPabSentAt) >= PAB_TASK_MIN_INTERVAL_MS)
            {
                sendPab(task, "running");
                lastPabTask = task;
                lastPabSentAt = now;
            }
            return;
        }
        // Membership days detection from chat text
        Integer days = extractMembershipDays(line);
        if (days != null) maybeSendMembershipDays(days, "chat");
    }

    // ---------------------- sending helpers ----------------------

    /**
     * Build webhook URL with user's token appended as a query parameter.
     */
    private String addToken(String baseUrl)
    {
        String tok = config.token();
        if (tok != null && !tok.isBlank())
        {
            return baseUrl + (baseUrl.contains("?") ? "&" : "?") + "token=" + tok.trim();
        }
        return baseUrl;
    }

    /**
     * Send a simple event with just the event type and sender.
     */
    private void sendSimpleEvent(String event)
    {
        try
        {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event", event);
            payload.put("sender", safeNameOrUnknown());
            payload.put("ts", Instant.now().toString());
            webhook.send(addToken(WEBHOOK_URL), "", payload);
        }
        catch (Exception ex)
        {
            log.warn("failed to send {} event: {}", event, ex.getMessage());
        }
    }

    /**
     * Send a PAccountBuilder task update.
     */
    private void sendPab(String task, String status)
    {
        try
        {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event", "pab_task");
            payload.put("plugin", "bdash");
            payload.put("sender", safeNameOrUnknown());
            if (task != null && !task.isEmpty()) payload.put("task", task);
            if (status != null && !status.isEmpty()) payload.put("status", status);
            payload.put("ts", Instant.now().toString());
            webhook.send(addToken(WEBHOOK_URL), "", payload);
        }
        catch (Exception ex)
        {
            log.warn("failed to send PAB task/status: {}", ex.getMessage());
        }
    }

    /**
     * Send a bank wealth snapshot. Captures bank GE, inventory GE, equipment GE, total GE and total GP.
     */
    private void sendBankSnapshot(String username, ItemContainer bank)
    {
        long bankGe = valueContainer(bank);
        ItemContainer inv = client.getItemContainer(InventoryID.INVENTORY.getId());
        ItemContainer eq  = client.getItemContainer(InventoryID.EQUIPMENT.getId());
        long invGe = valueContainer(inv);
        long eqGe  = valueContainer(eq);
        long totalGe = Math.max(0, bankGe) + Math.max(0, invGe) + Math.max(0, eqGe);
        long bankGpTotal = countItem(bank, 995) + (countItem(bank, 13204) * 1000L);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "bank_snapshot");
        payload.put("plugin", "bdash");
        payload.put("username", username);
        payload.put("bank_wealth_ge", bankGe);
        payload.put("inv_wealth_ge", invGe);
        payload.put("equip_wealth_ge", eqGe);
        payload.put("total_wealth_ge", totalGe);
        payload.put("bank_gp_total", bankGpTotal);
        payload.put("timestamp", Instant.now().toString());
        webhook.send(addToken(WEBHOOK_URL), "", payload);
    }

    /**
     * Send membership flag on login (P2P vs F2P). Uses world type to infer membership.
     */
    private void sendMembershipFlag()
    {
        try
        {
            EnumSet<WorldType> wt = client.getWorldType();
            boolean isMember = wt != null && wt.contains(WorldType.MEMBERS);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event", "membership_flag");
            payload.put("sender", safeNameOrUnknown());
            payload.put("is_member", isMember);
            payload.put("membership_checked_at", Instant.now().toString());
            webhook.send(addToken(WEBHOOK_URL), "", payload);
        }
        catch (Exception ex)
        {
            log.warn("membership flag send failed: {}", ex.getMessage());
        }
    }

    /**
     * Conditionally send membership days update if it changed and the cooldown elapsed.
     */
    private void maybeSendMembershipDays(int days, String source)
    {
        long now = System.currentTimeMillis();
        if (lastMembershipDays != null && lastMembershipDays == days
            && (now - lastMembershipSentAt) < MEMBERSHIP_MIN_INTERVAL_MS)
        {
            return;
        }
        lastMembershipDays = days;
        lastMembershipSentAt = now;
        try
        {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event", "membership_days");
            payload.put("sender", safeNameOrUnknown());
            payload.put("membership_days", days);
            payload.put("is_member", days > 0);
            payload.put("membership_checked_at", Instant.now().toString());
            payload.put("source", source);
            webhook.send(addToken(WEBHOOK_URL), "", payload);
        }
        catch (Exception ex)
        {
            log.warn("membership days send failed: {}", ex.getMessage());
        }
    }

    // ---------------------- utility methods ----------------------

    private long valueContainer(ItemContainer c)
    {
        if (c == null) return 0L;
        long sum = 0L;
        for (Item it : c.getItems())
        {
            if (it == null) continue;
            int id = it.getId();
            int qty = it.getQuantity();
            try
            {
                long price = Math.max(0, itemManager.getItemPrice(id));
                if (price > 0 && qty > 0)
                {
                    sum = safeAdd(sum, price * (long)qty);
                }
            }
            catch (Exception ignore)
            {
            }
        }
        return sum;
    }

    private long countItem(ItemContainer c, int itemId)
    {
        if (c == null) return 0L;
        long total = 0L;
        for (Item it : c.getItems())
        {
            if (it == null) continue;
            if (it.getId() == itemId)
            {
                int q = it.getQuantity();
                if (q > 0) total = safeAdd(total, q);
            }
        }
        return total;
    }

    private long safeAdd(long a, long b)
    {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0) return Long.MAX_VALUE; // saturate on overflow
        return r;
    }

    private String safeName()
    {
        try
        {
            return client.getLocalPlayer() != null ? client.getLocalPlayer().getName() : null;
        }
        catch (Exception ex)
        {
            return null;
        }
    }

    private String safeNameOrUnknown()
    {
        String n = safeName();
        return n == null ? "(unknown)" : n;
    }

    private static String sanitize(String s)
    {
        if (s == null) return null;
        String t = Text.removeTags(s);
        t = t.replace('\u00A0', ' ');
        t = t.replaceAll("\\s+", " ").trim();
        return t;
    }

    private Integer extractMembershipDays(String s)
    {
        Matcher m;
        m = MEMBERSHIP_RX_1.matcher(s); if (m.find()) return parseIntSafe(m.group(1));
        m = MEMBERSHIP_RX_2.matcher(s); if (m.find()) return parseIntSafe(m.group(1));
        m = MEMBERSHIP_RX_3.matcher(s); if (m.find()) return parseIntSafe(m.group(1));
        return null;
    }

    private Integer parseIntSafe(String s)
    {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Recursively search a widget group for membership days text.
     */
    private void tryParseMembershipFromGroup(int groupId)
    {
        final int MAX_CHILDREN = 2000;
        for (int child = 0; child < MAX_CHILDREN; child++)
        {
            Widget w = client.getWidget(groupId, child);
            if (w != null) scanWidgetRecursive(w);
        }
    }

    private void scanWidgetRecursive(Widget w)
    {
        if (w == null) return;
        String txt = null;
        try { txt = Text.removeTags(w.getText()); } catch (Exception ignore) {}
        if (txt != null && !txt.isEmpty())
        {
            Integer days = extractMembershipDays(txt);
            if (days != null) maybeSendMembershipDays(days, "ui");
        }
        Widget[] kids = w.getChildren();
        if (kids != null) for (Widget c : kids) scanWidgetRecursive(c);
    }
}
