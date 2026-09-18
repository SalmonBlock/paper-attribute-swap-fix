package com.salmonblock.pasf;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class SwapListener implements Listener {

    // Vanilla's swap window is only a tick or two. Four gives a bit of slack for a
    // laggy client without being long enough that anyone would notice.
    private static final int SWAP_WINDOW_TICKS = 4;

    // getSlot() for the offhand when you're clicking around your own inventory.
    private static final int OFFHAND_SLOT = 40;

    private final PASF plugin;
    private final NamespacedKey dmgKey;
    private final NamespacedKey spdKey;

    // Paper resets attackStrengthTicker somewhere after our handlers run, so we keep
    // last tick's value around to put back. The tick number rides along because the
    // ticker counts up every tick - writing back a stale number on its own quietly
    // rewinds the player's cooldown, which is the opposite of what we want.
    private final Map<UUID, Snapshot> tickerSnapshots = new HashMap<>();

    // Pending attribute cleanups, keyed by player, so a quick second swap doesn't
    // get its modifiers pulled out from under it by the first swap's timer.
    private final Map<UUID, BukkitTask> pendingCleanups = new HashMap<>();

    private Method getHandleMethod;
    private Field attackTickerField;
    private boolean tickerAvailable = true;

    public SwapListener(PASF plugin) {
        this.plugin = plugin;
        this.dmgKey = new NamespacedKey(plugin, "pasf-dmg");
        this.spdKey = new NamespacedKey(plugin, "pasf-spd");

        Bukkit.getScheduler().runTaskTimer(plugin, this::snapshotTickers, 1L, 1L);
    }

    private void snapshotTickers() {
        if (!plugin.isToggled()) return;

        int now = Bukkit.getCurrentTick();
        for (Player player : Bukkit.getOnlinePlayers()) {
            int ticker = getAttackTicker(player);
            if (ticker >= 0) {
                tickerSnapshots.put(player.getUniqueId(), new Snapshot(ticker, now));
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onHotbarSwap(PlayerItemHeldEvent event) {
        if (!plugin.isToggled()) return;
        handleSwap(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onHandSwap(PlayerSwapHandItemsEvent event) {
        if (!plugin.isToggled()) return;
        handleSwap(event.getPlayer(), event);
    }

    // Dropping the weapon takes it out of your hand just as surely as scrolling does.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (!plugin.isToggled()) return;
        handleSwap(event.getPlayer(), event);
    }

    // So does shuffling things about in the inventory screen, but only when the click
    // actually touches the hand - otherwise we'd be firing on every click in a chest.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!plugin.isToggled()) return;
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getClickedInventory() != player.getInventory()) return;

        int held = player.getInventory().getHeldItemSlot();
        boolean touchesHand = event.getSlot() == held
                || event.getSlot() == OFFHAND_SLOT
                || event.getHotbarButton() == held;
        if (!touchesHand) return;

        handleSwap(player, event);
    }

    private void handleSwap(Player player, Cancellable event) {
        Snapshot snapshot = tickerSnapshots.get(player.getUniqueId());

        // Read the attributes now. The fallback path below needs the pre-swap numbers
        // and by the time it runs the old item is long gone.
        double oldDamage = attrValue(player, Attribute.ATTACK_DAMAGE);
        double oldSpeed = attrValue(player, Attribute.ATTACK_SPEED);

        // Straight away, for anyone attacking in the same tick they swap. If a plugin
        // later in the chain cancels the swap this is near enough a no-op anyway,
        // since nothing will have reset the ticker.
        restoreTicker(player, snapshot);

        // And again next tick, in case Paper got to it after we did.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || !plugin.isToggled()) return;
            if (event.isCancelled()) return;

            restoreTicker(player, snapshot);

            if (!plugin.isConfigFound()) {
                applyFallbackModifiers(player, oldDamage, oldSpeed);
            }
        });
    }

    // Puts the ticker back where it would have been if the swap hadn't cleared it.
    // The snapshot came from an earlier tick, so add on however many ticks have gone
    // by since it was taken.
    private void restoreTicker(Player player, Snapshot snapshot) {
        if (snapshot == null) return;

        int elapsed = Bukkit.getCurrentTick() - snapshot.tick();
        if (elapsed < 0) return;

        setAttackTicker(player, snapshot.ticker() + elapsed);
    }

    // Only comes into play when we couldn't get at Paper's config toggle. Puts the
    // difference the swap made back on as a temporary modifier so the hit lands with
    // the old item's numbers.
    private void applyFallbackModifiers(Player player, double oldDamage, double oldSpeed) {
        UUID uuid = player.getUniqueId();

        // Clear out the last swap's modifiers before reading anything, or they get
        // counted into the "new" values and the difference comes out wrong.
        cancelPendingCleanup(uuid);
        cleanupModifiers(player);

        double newDamage = attrValue(player, Attribute.ATTACK_DAMAGE);
        double newSpeed = attrValue(player, Attribute.ATTACK_SPEED);

        applyTempModifier(player, Attribute.ATTACK_DAMAGE, dmgKey, oldDamage - newDamage);
        applyTempModifier(player, Attribute.ATTACK_SPEED, spdKey, oldSpeed - newSpeed);

        BukkitTask cleanup = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            pendingCleanups.remove(uuid);
            cleanupModifiers(player);
        }, SWAP_WINDOW_TICKS);
        pendingCleanups.put(uuid, cleanup);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        tickerSnapshots.remove(uuid);
        cancelPendingCleanup(uuid);
        cleanupModifiers(event.getPlayer());
    }

    // Called when the plugin shuts down or gets switched off. Everything we were
    // holding goes, and nothing is left hanging on a player who's still online.
    public void reset() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            cleanupModifiers(player);
        }
        for (BukkitTask task : pendingCleanups.values()) {
            task.cancel();
        }
        pendingCleanups.clear();
        tickerSnapshots.clear();
    }

    private void cancelPendingCleanup(UUID uuid) {
        BukkitTask pending = pendingCleanups.remove(uuid);
        if (pending != null) {
            pending.cancel();
        }
    }

    // NaN rather than zero when the attribute is missing, so a bogus reading can't
    // slip through as a real difference and get applied.
    private double attrValue(Player player, Attribute attribute) {
        AttributeInstance inst = player.getAttribute(attribute);
        return inst != null ? inst.getValue() : Double.NaN;
    }

    private void applyTempModifier(Player player, Attribute attribute,
                                   NamespacedKey key, double amount) {
        if (!Double.isFinite(amount) || amount == 0) return;

        AttributeInstance inst = player.getAttribute(attribute);
        if (inst == null) return;

        inst.addTransientModifier(new AttributeModifier(
                key, amount, AttributeModifier.Operation.ADD_NUMBER));
    }

    private void cleanupModifiers(Player player) {
        removeMod(player, Attribute.ATTACK_DAMAGE, dmgKey);
        removeMod(player, Attribute.ATTACK_SPEED, spdKey);
    }

    private void removeMod(Player player, Attribute attribute, NamespacedKey key) {
        AttributeInstance inst = player.getAttribute(attribute);
        if (inst == null) return;

        try {
            inst.removeModifier(key);
        } catch (IllegalArgumentException ignored) {
            // Nothing of ours on there, which is fine.
        }
    }

    private void ensureReflection(Player player) {
        if (attackTickerField != null || !tickerAvailable) return;

        try {
            getHandleMethod = player.getClass().getMethod("getHandle");
            Object handle = getHandleMethod.invoke(player);

            Class<?> clazz = handle.getClass();
            while (clazz != null) {
                for (Field f : clazz.getDeclaredFields()) {
                    if (f.getName().equals("attackStrengthTicker") && f.getType() == int.class) {
                        f.setAccessible(true);
                        attackTickerField = f;
                        return;
                    }
                }
                clazz = clazz.getSuperclass();
            }

            plugin.getLogger().warning("Couldn't find attackStrengthTicker, so cooldowns will"
                    + " reset on swap. Probably a Paper version this build wasn't made for.");
            tickerAvailable = false;
        } catch (Exception e) {
            plugin.getLogger().warning("Reflection into the player handle failed: " + e.getMessage());
            tickerAvailable = false;
        }
    }

    private int getAttackTicker(Player player) {
        ensureReflection(player);
        if (!tickerAvailable) return -1;

        try {
            return attackTickerField.getInt(getHandleMethod.invoke(player));
        } catch (Exception e) {
            return giveUpOnTicker("read", e);
        }
    }

    private void setAttackTicker(Player player, int value) {
        ensureReflection(player);
        if (!tickerAvailable) return;

        try {
            attackTickerField.setInt(getHandleMethod.invoke(player), value);
        } catch (Exception e) {
            giveUpOnTicker("write", e);
        }
    }

    // If it fails once it'll fail every tick, and a log full of the same warning helps
    // nobody. Say it once and stop trying.
    private int giveUpOnTicker(String what, Exception e) {
        plugin.getLogger().warning("Couldn't " + what + " attackStrengthTicker (" + e.getMessage()
                + "), giving up on cooldown preservation for this session.");
        tickerAvailable = false;
        return -1;
    }

    private record Snapshot(int ticker, int tick) {}
}
