package dev.blockparty;

import java.lang.reflect.Method;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Tells whether a player is busy in another minigame (MobArena or TNTRun), so an event does
 * not pull them out of it. Both are optional and read by reflection: without them, or if
 * their API changes, nobody counts as busy.
 */
final class OtrosMinijuegos {

    private OtrosMinijuegos() {
    }

    static boolean busy(Player player) {
        return inMobArena(player) || inTntRun(player);
    }

    private static boolean inMobArena(Player player) {
        Plugin mobArena = Bukkit.getPluginManager().getPlugin("MobArena");
        if (mobArena == null || !mobArena.isEnabled()) {
            return false;
        }
        try {
            ClassLoader loader = mobArena.getClass().getClassLoader();
            Class<?> masterType = Class.forName("com.garbagemule.MobArena.framework.ArenaMaster", false, loader);
            Object master = mobArena.getClass().getMethod("getArenaMaster").invoke(mobArena);
            Method withPlayer = masterType.getMethod("getArenaWithPlayer", Player.class);
            return master != null && withPlayer.invoke(master, player) != null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return false;
        }
    }

    private static boolean inTntRun(Player player) {
        Plugin tntRun = Bukkit.getPluginManager().getPlugin("TNTRun_reloaded");
        if (tntRun == null || !tntRun.isEnabled()) {
            return false;
        }
        try {
            Object arenas = tntRun.getClass().getField("amanager").get(tntRun);
            Object arena = arenas.getClass().getMethod("getPlayerArena", String.class).invoke(arenas, player.getName());
            return arena != null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return false;
        }
    }
}
