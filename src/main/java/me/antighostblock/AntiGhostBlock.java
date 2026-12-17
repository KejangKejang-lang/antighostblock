package me.antighostblock;

import io.papermc.paper.event.block.BlockDamageAbortEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

public class AntiGhostBlock extends JavaPlugin implements Listener {

    // blok yang sedang ditambang pemain
    private static final class Pending {
        final Location loc;
        final Material type;
        volatile long lastActive;
        volatile long lastResend;
        volatile int resends;

        Pending(Block b, long tick) {
            this.loc = b.getLocation();
            this.type = b.getType();
            this.lastActive = tick;
            this.lastResend = tick;
        }

        boolean at(Block b) {
            return b.getX() == loc.getBlockX() && b.getY() == loc.getBlockY()
                    && b.getZ() == loc.getBlockZ() && b.getWorld().equals(loc.getWorld());
        }
    }

    // keadaan per pemain: hitungan tick, perkiraan lag, dan blok yang sedang ditambang
    private static final class PState {
        final AtomicLong ticks = new AtomicLong();
        volatile long lastNanos;
        volatile double ema = 50.0;
        volatile Pending mining;
    }

    private final Map<UUID, PState> states = new ConcurrentHashMap<>();

    private double thresholdTps;
    private boolean onlyWhenLag, blocksEnabled, itemsEnabled;
    private long idleTicks, resendInterval, itemInterval;
    private int maxResends, maxItemResyncs;
    private double itemRadius;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        thresholdTps = getConfig().getDouble("lag.threshold-tps", 15.0);
        onlyWhenLag = getConfig().getBoolean("lag.only-when-lag", true);
        blocksEnabled = getConfig().getBoolean("blocks.enabled", true);
        idleTicks = Math.max(1L, getConfig().getLong("blocks.idle-ticks", 15L));
        resendInterval = Math.max(1L, getConfig().getLong("blocks.resend-interval-ticks", 20L));
        maxResends = Math.max(1, getConfig().getInt("blocks.max-resends", 6));
        itemsEnabled = getConfig().getBoolean("items.enabled", true);
        itemInterval = Math.max(1L, getConfig().getLong("items.resync-interval-ticks", 20L));
        maxItemResyncs = Math.max(1, getConfig().getInt("items.max-resyncs", 5));
        itemRadius = Math.max(4.0, getConfig().getDouble("items.radius", 24.0));

        getServer().getPluginManager().registerEvents(this, this);
        for (Player p : Bukkit.getOnlinePlayers()) startMeter(p);
        getLogger().info("AntiGhostBlock aktif.");
    }

    private static double tps(PState st) {
        return Math.min(20.0, 1000.0 / Math.max(1.0, st.ema));
    }

    // satu tugas per pemain, berjalan tiap tick di scheduler milik pemain (aman di Folia)
    private void startMeter(Player p) {
        PState st = states.computeIfAbsent(p.getUniqueId(), k -> new PState());
        p.getScheduler().runAtFixedRate(this, t -> tick(p, st),
                () -> states.remove(p.getUniqueId()), 1L, 1L);
    }

    private void tick(Player p, PState st) {
        long now = System.nanoTime();
        if (st.lastNanos != 0L) {
            double ms = (now - st.lastNanos) / 1_000_000.0;
            st.ema += (ms - st.ema) * 0.15;
        }
        st.lastNanos = now;
        long tick = st.ticks.incrementAndGet();
        Pending pm = st.mining;
        if (pm != null) checkPending(p, st, pm, tick);
    }

    private void checkPending(Player p, PState st, Pending pm, long tick) {
        if (!blocksEnabled) {
            st.mining = null;
            return;
        }
        if (tick - pm.lastActive < idleTicks) return;                 // masih menambang
        if (onlyWhenLag && tps(st) >= thresholdTps) {                 // tidak lag: lepaskan
            st.mining = null;
            return;
        }
        if (pm.resends >= maxResends) {
            st.mining = null;
            return;
        }
        if (tick - pm.lastResend < resendInterval) return;
        pm.lastResend = tick;
        pm.resends++;

        final Location loc = pm.loc;
        final Material original = pm.type;
        // baca data blok dari region pemilik blok, lalu kirim ke pemain
        Bukkit.getRegionScheduler().run(this, loc, t -> {
            Block b = loc.getBlock();
            p.sendBlockChange(loc, b.getBlockData());
            if (b.getType() != original) st.mining = null;           // sudah berubah di server
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(BlockDamageEvent e) {
        PState st = states.get(e.getPlayer().getUniqueId());
        if (st == null) return;
        Block b = e.getBlock();
        Pending pm = st.mining;
        if (pm == null || !pm.at(b)) {
            st.mining = new Pending(b, st.ticks.get());
        } else {
            pm.lastActive = st.ticks.get();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSwing(PlayerAnimationEvent e) {
        PState st = states.get(e.getPlayer().getUniqueId());
        if (st == null) return;
        Pending pm = st.mining;
        if (pm != null) pm.lastActive = st.ticks.get();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAbort(BlockDamageAbortEvent e) {
        PState st = states.get(e.getPlayer().getUniqueId());
        if (st == null) return;
        Pending pm = st.mining;
        if (pm != null && pm.at(e.getBlock())) st.mining = null;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBreak(BlockBreakEvent e) {
        Player p = e.getPlayer();
        PState st = states.get(p.getUniqueId());
        if (st != null) {
            Pending pm = st.mining;
            if (pm != null && pm.at(e.getBlock())) st.mining = null;   // benar-benar hancur
        }
        if (e.isCancelled()) {
            // dibatalkan plugin lain: kembalikan tampilan blok
            p.sendBlockChange(e.getBlock().getLocation(), e.getBlock().getBlockData());
        }
    }

    // item drop dari blok yang dihancurkan pemain
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrop(BlockDropItemEvent e) {
        if (!itemsEnabled) return;
        PState st = states.get(e.getPlayer().getUniqueId());
        if (onlyWhenLag && (st == null || tps(st) >= thresholdTps)) return;

        List<UUID> ids = new ArrayList<>();
        for (Item it : e.getItems()) ids.add(it.getUniqueId());
        if (ids.isEmpty()) return;

        final Location loc = e.getBlock().getLocation();
        // item baru masuk ke dunia setelah event; cari lewat region pemilik lokasi
        Bukkit.getRegionScheduler().runDelayed(this, loc, t -> {
            for (UUID id : ids) {
                Entity en = loc.getWorld().getEntity(id);
                if (en instanceof Item it && it.isValid()) trackItem(it);
            }
        }, 2L);
    }

    // kirim ulang tampilan item ke pemain sekitar beberapa kali, sampai diambil atau habis percobaan
    private void trackItem(Item it) {
        final int[] n = {0};
        it.getScheduler().runAtFixedRate(this, t -> {
            if (!it.isValid() || n[0]++ >= maxItemResyncs) {
                t.cancel();
                return;
            }
            for (Entity near : it.getNearbyEntities(itemRadius, itemRadius, itemRadius)) {
                if (near instanceof Player pl) {
                    pl.getScheduler().run(this, t2 -> {
                        if (pl.isOnline() && it.isValid()) {
                            pl.hideEntity(this, it);
                            pl.showEntity(this, it);
                        }
                    }, null);
                }
            }
        }, null, itemInterval, itemInterval);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        startMeter(e.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        states.remove(e.getPlayer().getUniqueId());
    }
}
