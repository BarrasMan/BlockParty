package dev.blockparty;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.logging.Level;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Adds the settings of newer versions to an existing config.yml, once per version
 * ("config-version"), keeping every value the admin already changed. Settings the admin
 * deleted on purpose (a melody, for example) are not added back on later restarts.
 */
final class ActualizarConfig {

    static final int VERSION = 3;

    /** Settings added in config version 2 (BlockParty 1.1.0). */
    private static final List<String> ADDED_IN_2 = List.of(
            "rondas.memoria",
            "potenciadores.tipos.congelar",
            "potenciadores.tipos.teletransporte",
            "potenciadores.tipos.empuje",
            "potenciadores.tipos.repintar",
            "potenciadores.segundos-congelar",
            "potenciadores.segundos-empuje",
            "potenciadores.fuerza-empuje",
            "potenciadores.radio-repintar",
            "sonidos.memoria-empieza",
            "sonidos.memoria-oculta",
            "sonidos.congelar",
            "sonidos.teletransporte",
            "sonidos.empuje",
            "sonidos.repintar",
            "musica.melodias.fur-elise",
            "musica.melodias.can-can",
            "musica.melodias.mountain-king",
            "musica.melodias.cucaracha");

    /** Settings added in config version 3 (BlockParty 1.2.0). */
    private static final List<String> ADDED_IN_3 = List.of(
            "rondas.empate-otra-ronda",
            "rondas.muerte-subita",
            "sonidos.muerte-subita");

    private ActualizarConfig() {
    }

    /** Returns true if config.yml was changed. */
    static boolean update(JavaPlugin plugin) {
        File file = new File(plugin.getDataFolder(), "config.yml");
        if (!file.exists()) {
            return false;
        }
        YamlConfiguration user = YamlConfiguration.loadConfiguration(file);
        int version = user.getInt("config-version", 1);
        if (version >= VERSION) {
            return false;
        }
        YamlConfiguration defaults;
        try (InputStream in = plugin.getResource("config.yml")) {
            if (in == null) {
                return false;
            }
            defaults = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return false;
        }
        int added = 0;
        List<String> paths = new java.util.ArrayList<>();
        if (version < 2) {
            paths.addAll(ADDED_IN_2);
        }
        paths.addAll(ADDED_IN_3);
        for (String path : paths) {
            if (!user.contains(path) && defaults.contains(path)) {
                added += copy(defaults, user, path);
            }
        }
        user.set("config-version", VERSION);
        user.setComments("config-version", defaults.getComments("config-version"));
        try {
            user.save(file);
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Could not update config.yml", e);
            return false;
        }
        plugin.getLogger().info("config.yml updated to version " + VERSION + ": " + added + " new setting(s) added.");
        return true;
    }

    /** Copies a value or a whole section (key by key, with its comments). */
    private static int copy(YamlConfiguration from, YamlConfiguration to, String path) {
        if (from.isConfigurationSection(path)) {
            ConfigurationSection section = from.getConfigurationSection(path);
            to.createSection(path);
            to.setComments(path, from.getComments(path));
            to.setInlineComments(path, from.getInlineComments(path));
            int count = 0;
            for (String key : section.getKeys(false)) {
                count += copy(from, to, path + "." + key);
            }
            return count;
        }
        to.set(path, from.get(path));
        to.setComments(path, from.getComments(path));
        to.setInlineComments(path, from.getInlineComments(path));
        return 1;
    }
}
