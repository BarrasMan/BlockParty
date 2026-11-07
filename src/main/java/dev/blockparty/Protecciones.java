package dev.blockparty;

import java.util.Locale;

import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.Location;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.persistence.PersistentDataType;

/**
 * Rules for players inside an arena. Everything runs at HIGHEST priority, after
 * WorldGuard, so a region that allows something can't override these rules.
 */
final class Protecciones implements Listener {

    private final BlockParty plugin;

    Protecciones(BlockParty plugin) {
        this.plugin = plugin;
    }

    private boolean inArena(Object entity) {
        return entity instanceof Player player && plugin.partidaOf(player.getUniqueId()) != null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(EntityDamageEvent event) {
        // No damage at all: falling off the floor is detected by height, not by damage.
        if (inArena(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    /**
     * The push stick power-up. Paper fires this before any PvP or damage check, so it works
     * even in worlds or regions with PvP off; the hit itself is cancelled (no damage).
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreAttack(io.papermc.paper.event.player.PrePlayerAttackEntityEvent event) {
        if (!(event.getAttacked() instanceof Player victim)) {
            return;
        }
        Partida partida = plugin.partidaOf(event.getPlayer().getUniqueId());
        if (partida != null && partida == plugin.partidaOf(victim.getUniqueId())
                && partida.tryPush(event.getPlayer(), victim)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAttack(EntityDamageByEntityEvent event) {
        Object attacker = event.getDamager();
        if (attacker instanceof Projectile projectile) {
            attacker = projectile.getShooter();
        }
        if (inArena(attacker) || inArena(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHunger(FoodLevelChangeEvent event) {
        if (inArena(event.getEntity())) {
            event.setCancelled(true);
            event.getEntity().setFoodLevel(20);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBreak(BlockBreakEvent event) {
        if (inArena(event.getPlayer()) || plugin.isActiveFloor(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlace(BlockPlaceEvent event) {
        if (inArena(event.getPlayer()) || plugin.isActiveFloor(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrop(PlayerDropItemEvent event) {
        if (inArena(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPickup(EntityPickupItemEvent event) {
        Item item = event.getItem();
        String powerupArena = item.getItemStack().hasItemMeta()
                ? item.getItemStack().getItemMeta().getPersistentDataContainer()
                        .get(plugin.powerupKey(), PersistentDataType.STRING)
                : null;
        if (powerupArena != null) {
            event.setCancelled(true);
            if (event.getEntity() instanceof Player player) {
                Partida partida = plugin.partidaOf(player.getUniqueId());
                if (partida != null && partida.arena.name.equalsIgnoreCase(powerupArena)
                        && partida.isAlive(player.getUniqueId())) {
                    partida.pickUpPowerup(player, item);
                }
            }
            return;
        }
        if (inArena(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        if (inArena(event.getWhoClicked())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (inArena(event.getWhoClicked())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSwapHands(PlayerSwapHandItemsEvent event) {
        if (inArena(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (plugin.isLeaveItem(event.getItem())) {
            event.setCancelled(true);
            if (event.getHand() != EquipmentSlot.HAND || !event.getAction().isRightClick()) {
                return;
            }
            if (inArena(player)) {
                player.performCommand("bp leave");
            } else {
                // Kept by mistake outside a game: it has no use there.
                plugin.removeLeaveItems(player);
            }
            return;
        }
        if (inArena(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        if (inArena(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPearl(PlayerTeleportEvent event) {
        if (inArena(event.getPlayer()) && (event.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL
                || event.getCause() == PlayerTeleportEvent.TeleportCause.CONSUMABLE_EFFECT)) {
            event.setCancelled(true);
        }
    }

    /**
     * Someone in a game was teleported far away by a command or another plugin (/spawn, /tp,
     * a staff member with bypass...). They are taken out of the game properly, so the arena and
     * its signs stop counting them, and then sent where they were going.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleportAway(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        Partida partida = plugin.partidaOf(player.getUniqueId());
        if (partida == null || !farFromArena(partida.arena, event.getTo())) {
            return;
        }
        Location destination = event.getTo().clone();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || plugin.partidaOf(player.getUniqueId()) != partida) {
                return;
            }
            partida.leave(player, true);
            plugin.mensajes().send(player, "has-salido", java.util.Map.of("arena", partida.arena.name));
            player.teleport(destination);
        });
    }

    private static boolean farFromArena(Arena arena, Location to) {
        // The spectator point counts too: eliminated players are sent there and must stay in the game.
        return to != null && far(arena.lobby, to) && far(arena.spawn, to) && far(arena.spectator, to);
    }

    private static boolean far(Location point, Location to) {
        return point == null || point.getWorld() == null || to.getWorld() == null
                || !point.getWorld().equals(to.getWorld()) || point.distanceSquared(to) > 150 * 150;
    }

    /** Only whitelisted commands work inside an arena (teleports like /spawn, /home, /is go are blocked). */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (!inArena(player) || player.hasPermission("blockparty.bypass.comandos")) {
            return;
        }
        String label = event.getMessage().substring(1).split(" ")[0].toLowerCase(Locale.ROOT);
        int colon = label.indexOf(':');
        if (colon >= 0) {
            label = label.substring(colon + 1);
        }
        if (label.equals("bp") || label.equals("blockparty") || plugin.ajustes().allowedCommands.contains(label)) {
            return;
        }
        event.setCancelled(true);
        plugin.mensajes().send(player, "comando-bloqueado");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Partida partida = plugin.partidaOf(event.getPlayer().getUniqueId());
        if (partida != null) {
            // Their things stay saved on disk and come back when they reconnect.
            partida.leave(event.getPlayer(), false);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (EstadoJugador.hasSaved(plugin.getDataFolder(), player.getUniqueId())) {
            // Left a game by disconnecting or a server crash: give everything back.
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (player.isOnline() && plugin.partidaOf(player.getUniqueId()) == null) {
                    plugin.restoreSaved(player);
                }
            }, 5L);
        }
    }
}
