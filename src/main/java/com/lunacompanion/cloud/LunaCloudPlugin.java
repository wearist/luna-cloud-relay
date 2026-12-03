package com.lunacompanion.cloud;

import com.google.inject.Provides;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.inject.Inject;
import net.runelite.api.Actor;
import net.runelite.api.Client;
import net.runelite.api.ItemComposition;
import net.runelite.api.NPC;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.InteractingChanged;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.NpcSpawned;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.game.ItemStack;
import net.runelite.client.game.NpcUtil;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@PluginDescriptor(
        name = "Luna Cloud Co-host"
    )
    public class LunaCloudPlugin extends Plugin
    {
            private static final int MAX_ITEMS_PER_EVENT = 100;
            private static final int DELAYED_LOOT_TIMEOUT_TICKS = 12;
            private static final int RECENT_LOOT_TTL_TICKS = 20;
            private static final int TARGET_REFRESH_TICKS = 100;
            private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json");
            private static final Logger log = LoggerFactory.getLogger(LunaCloudPlugin.class);

    @Inject
            private Client client;

    @Inject
            private LunaCloudConfig config;

    @Inject
            private NpcUtil npcUtil;

    @Inject
            private OkHttpClient httpClient;

    private final AtomicBoolean configWarningLogged = new AtomicBoolean();
            private final AtomicBoolean queueWarningLogged = new AtomicBoolean();
            private final Deque<PendingKill> pendingKills = new ArrayDeque<>();
            private final Map<Integer, RecentLoot> recentLoot = new HashMap<>();
            private String lastTargetName = "";
            private int gameTickCount;
            private ExecutorService eventExecutor;

    @Override
            protected void startUp()
        {
                    configWarningLogged.set(false);
                    queueWarningLogged.set(false);
                    pendingKills.clear();
                    recentLoot.clear();
                    lastTargetName = "";
                    gameTickCount = 0;
                    eventExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                                                                       new ArrayBlockingQueue<>(64), runnable -> {
                                                                                           Thread thread = new Thread(runnable, "luna-cloud-events");
                                                                                           thread.setDaemon(true);
                                                                                           return thread;
                                                                       });
                    log.info("Luna Cloud Co-host is ready; game events are sent only when its HTTPS endpoint and secret are configured.");
        }

    @Override
            protected void shutDown()
        {
                    pendingKills.clear();
                    recentLoot.clear();
                    lastTargetName = "";
                    if (eventExecutor != null)
                    {
                                    eventExecutor.shutdownNow();
                                    eventExecutor = null;
                    }
        }

    @Subscribe
            public void onNpcLootReceived(NpcLootReceived event)
        {
                    if (event.getNpc() == null || event.getNpc().getName() == null)
                    {
                                    return;
                    }
                    List<LootItem> items = readLootItems(event.getItems());
                    if (items.isEmpty())
                    {
                                    return;
                    }

                NPC npc = event.getNpc();
                    for (PendingKill pendingKill : pendingKills)
                        {
                                        if (pendingKill.npc == npc)
                                        {
                                                            int remaining = MAX_ITEMS_PER_EVENT - pendingKill.items.size();
                                                            pendingKill.items.addAll(items.subList(0, Math.min(remaining, items.size())));
                                                            return;
                                        }
                        }

                recentLoot.put(npc.getIndex(), new RecentLoot(npc, gameTickCount + RECENT_LOOT_TTL_TICKS));
                    sendLootEvent(npc.getName(), items);
        }

    @Subscribe
            public void onInteractingChanged(InteractingChanged event)
        {
                    Actor localPlayer = client.getLocalPlayer();
                    if (localPlayer == null || event.getSource() != localPlayer)
                    {
                                    return;
                    }
                    Actor target = event.getTarget();
                    String npcName = target instanceof NPC ? target.getName() : null;
                    String nextTargetName = npcName == null ? "" : npcName.trim();
                    if (nextTargetName.equals(lastTargetName))
                    {
                                    return;
                    }
                    lastTargetName = nextTargetName;
                    sendTargetEvent(nextTargetName);
        }

    @Subscribe
            public void onNpcDespawned(NpcDespawned event)
        {
                    NPC npc = event.getNpc();
                    int npcIndex = npc.getIndex();
                    if (!npcUtil.isDying(npc))
                    {
                                    recentLoot.remove(npcIndex);
                                    return;
                    }

                RecentLoot loot = recentLoot.get(npcIndex);
                    if (loot != null && loot.npc == npc)
                    {
                                    recentLoot.remove(npcIndex);
                                    return;
                    }
                    for (PendingKill pendingKill : pendingKills)
                        {
                                        if (pendingKill.npc == npc)
                                        {
                                                            return;
                                        }
                        }
                    pendingKills.addLast(new PendingKill(
                                    npc,
                                    npc.getName(),
                                    gameTickCount + DELAYED_LOOT_TIMEOUT_TICKS
                                ));
        }

    @Subscribe
            public void onNpcSpawned(NpcSpawned event)
        {
                    recentLoot.remove(event.getNpc().getIndex());
        }

    @Subscribe
            public void onGameTick(GameTick event)
        {
                    gameTickCount++;
                    if (gameTickCount % TARGET_REFRESH_TICKS == 0)
                    {
                                    Actor localPlayer = client.getLocalPlayer();
                                    Actor target = localPlayer == null ? null : localPlayer.getInteracting();
                                    String npcName = target instanceof NPC ? target.getName() : null;
                                    String nextTargetName = npcName == null ? "" : npcName.trim();
                                    if (!nextTargetName.equals(lastTargetName) || !nextTargetName.isEmpty())
                                    {
                                                        lastTargetName = nextTargetName;
                                                        sendTargetEvent(nextTargetName);
                                    }
                    }
                    Iterator<Map.Entry<Integer, RecentLoot>> recentIterator = recentLoot.entrySet().iterator();
                    while (recentIterator.hasNext())
                        {
                                        if (recentIterator.next().getValue().expiresAtTick <= gameTickCount)
                                        {
                                                            recentIterator.remove();
                                        }
                        }
                    while (!pendingKills.isEmpty())
                        {
                                        PendingKill pendingKill = pendingKills.peekFirst();
                                        if (pendingKill.items.isEmpty() && pendingKill.expiresAtTick > gameTickCount)
                                        {
                                                            break;
                                        }
                                        pendingKills.removeFirst();
                                        sendLootEvent(pendingKill.npcName, pendingKill.items);
                        }
        }

    private List<LootItem> readLootItems(Collection<ItemStack> receivedItems)
        {
                    if (receivedItems == null || receivedItems.isEmpty())
                    {
                                    return List.of();
                    }
                    List<LootItem> items = new ArrayList<>();
                    for (ItemStack stack : receivedItems)
                        {
                                        if (stack == null || stack.getQuantity() <= 0 || items.size() >= MAX_ITEMS_PER_EVENT)
                                        {
                                                            continue;
                                        }
                                        ItemComposition definition = client.getItemDefinition(stack.getId());
                                        if (definition == null || definition.getName() == null || definition.getName().isBlank())
                                        {
                                                            continue;
                                        }
                                        items.add(new LootItem(definition.getName(), stack.getQuantity()));
                        }
                    return items;
        }

    private void sendLootEvent(String npcName, List<LootItem> items)
        {
                    String endpoint = config.endpoint().trim();
                    String secret = config.sharedSecret().trim();
                    URI endpointUri = validEndpoint(endpoint);
                    if (endpointUri == null || secret.isEmpty())
                    {
                                    if (configWarningLogged.compareAndSet(false, true))
                                    {
                                                        log.warn("No loot events sent. Configure an HTTPS /events/loot endpoint and cloud shared secret in the plugin settings.");
                                    }
                                    return;
                    }
                    String payload = toJson(UUID.randomUUID().toString(), npcName, items);
                    sendEvent(endpointUri, secret, payload, "NPC loot");
        }

    private void sendTargetEvent(String npcName)
        {
                    String endpoint = config.endpoint().trim();
                    String secret = config.sharedSecret().trim();
                    URI lootEndpoint = validEndpoint(endpoint);
                    if (lootEndpoint == null || secret.isEmpty())
                    {
                                    if (configWarningLogged.compareAndSet(false, true))
                                    {
                                                        log.warn("No target events sent. Configure an HTTPS /events/loot endpoint and cloud shared secret in the plugin settings.");
                                    }
                                    return;
                    }
                    URI targetEndpoint = targetEndpoint(lootEndpoint);
                    String payload = toTargetJson(UUID.randomUUID().toString(), npcName);
                    sendEvent(targetEndpoint, secret, payload, "NPC target");
        }

    private void sendEvent(URI endpoint, String secret, String payload, String eventName)
        {
                    ExecutorService executor = eventExecutor;
                    OkHttpClient currentHttpClient = httpClient;
                    if (executor == null || currentHttpClient == null)
                    {
                                    return;
                    }
                    try
                        {
                                        executor.execute(() -> postEvent(currentHttpClient, endpoint, secret, payload, eventName));
                        }
                    catch (RejectedExecutionException ex)
                        {
                                        if (queueWarningLogged.compareAndSet(false, true))
                                        {
                                                            log.warn("Luna cloud event queue is full; some game events may be missed until the network recovers.");
                                        }
                        }
        }

    private static URI validEndpoint(String endpoint)
        {
                    try
                        {
                                        URI uri = URI.create(endpoint);
                                        if (!"https".equalsIgnoreCase(uri.getScheme())
                                                            || uri.getHost() == null
                                                            || !uri.getPath().endsWith("/events/loot")
                                                            || uri.getUserInfo() != null)
                                        {
                                                            return null;
                                        }
                                        return uri;
                        }
                    catch (IllegalArgumentException ex)
                        {
                                        return null;
                        }
        }

    private static URI targetEndpoint(URI lootEndpoint)
        {
                    String path = lootEndpoint.getRawPath();
                    String basePath = path.substring(0, path.length() - "/loot".length());
                    return URI.create(lootEndpoint.getScheme() + "://" + lootEndpoint.getRawAuthority()
                                                  + basePath + "/target");
        }

    private void postEvent(
                OkHttpClient client,
                URI endpoint,
                String secret,
                String payload,
                String eventName
            )
        {
                    try
                        {
                                        Request request = new Request.Builder()
                                                            .url(endpoint.toString())
                                                            .header("Authorization", "Bearer " + secret)
                                                            .post(RequestBody.create(JSON_MEDIA_TYPE, payload))
                                                            .build();
                                        Call call = client.newCall(request);
                                        call.timeout().timeout(10, TimeUnit.SECONDS);
                                        try (Response response = call.execute())
                                            {
                                                                if (response.code() != 202)
                                                                {
                                                                                        log.warn("Cloud service rejected an {} event (HTTP {}).", eventName, response.code());
                                                                }
                                            }
                        }
                    catch (InterruptedIOException ex)
                        {
                                        if (Thread.currentThread().isInterrupted())
                                        {
                                                            Thread.currentThread().interrupt();
                                                            return;
                                        }
                                        log.warn("Could not send an {} event to the cloud service.", eventName, ex);
                        }
                    catch (IOException ex)
                        {
                                        log.warn("Could not send an {} event to the cloud service.", eventName, ex);
                        }
        }

    private static String toTargetJson(String eventId, String npcName)
        {
                    return "{\"eventId\":\"" + escapeJson(eventId)
                                    + "\",\"npcName\":\"" + escapeJson(npcName) + "\"}";
        }

    private static String toJson(String eventId, String npcName, List<LootItem> items)
        {
                    StringBuilder json = new StringBuilder("{\"eventId\":\"")
                                    .append(escapeJson(eventId))
                                    .append("\",\"npcName\":\"")
                                    .append(escapeJson(npcName))
                                    .append("\",\"items\":[");
                    for (int index = 0; index < items.size(); index++)
                        {
                                        if (index > 0)
                                        {
                                                            json.append(',');
                                        }
                                        LootItem item = items.get(index);
                                        json.append("{\"name\":\"")
                                                            .append(escapeJson(item.name))
                                                            .append("\",\"quantity\":")
                                                            .append(item.quantity)
                                                            .append('}');
                        }
                    return json.append("]}").toString();
        }

    private static String escapeJson(String value)
        {
                    StringBuilder escaped = new StringBuilder(value.length() + 8);
                    for (int index = 0; index < value.length(); index++)
                        {
                                        char character = value.charAt(index);
                                        switch (character)
                                            {
                                                case '"':
                                                                        escaped.append("\\\"");
                                                                        break;
                                                case '\\':
                                                                        escaped.append("\\\\");
                                                                        break;
                                                case '\b':
                                                                        escaped.append("\\b");
                                                                        break;
                                                case '\f':
                                                                        escaped.append("\\f");
                                                                        break;
                                                case '\n':
                                                                        escaped.append("\\n");
                                                                        break;
                                                case '\r':
                                                                        escaped.append("\\r");
                                                                        break;
                                                case '\t':
                                                                        escaped.append("\\t");
                                                                        break;
                                                default:
                                                                        if (character < 0x20)
                                                                        {
                                                                                                    escaped.append(String.format("\\u%04x", (int) character));
                                                                        }
                                                                        else
                                                                        {
                                                                                                    escaped.append(character);
                                                                        }
                                            }
                        }
                    return escaped.toString();
        }

    @Provides
            LunaCloudConfig provideConfig(ConfigManager configManager)
        {
                    return configManager.getConfig(LunaCloudConfig.class);
        }

    private static final class LootItem
        {
                    private final String name;
                    private final int quantity;

                private LootItem(String name, int quantity)
            {
                            this.name = name;
                            this.quantity = quantity;
            }
        }

    private static final class PendingKill
        {
                    private final NPC npc;
                    private final String npcName;
                    private final int expiresAtTick;
                    private final List<LootItem> items = new ArrayList<>();

                private PendingKill(NPC npc, String npcName, int expiresAtTick)
            {
                            this.npc = npc;
                            this.npcName = npcName;
                            this.expiresAtTick = expiresAtTick;
            }
        }

    private static final class RecentLoot
        {
                    private final NPC npc;
                    private final int expiresAtTick;

                private RecentLoot(NPC npc, int expiresAtTick)
            {
                            this.npc = npc;
                            this.expiresAtTick = expiresAtTick;
            }
        }
    }
