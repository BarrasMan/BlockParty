package dev.blockparty;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

/**
 * Runtime of one arena: lobby, countdown, rounds and the end of the game. Everything
 * is driven by a single task that runs every tick, and only while it has work to do
 * (countdown, a game, or blocks left to change).
 */
final class Partida {

    enum Estado { ESPERANDO, CUENTA_ATRAS, JUGANDO, TERMINANDO, RESTAURANDO }

    /** MEMORIA: memory round, the floor is shown for a few seconds before it turns grey. */
    private enum Fase { PINTANDO, MEMORIA, MUSICA, REACCION, QUITANDO, CAYENDO }

    /** One pending block change of the floor. */
    private record Cambio(int index, BlockData data) {
    }

    private static final BlockData AIR = Material.AIR.createBlockData();

    private final BlockParty plugin;
    final Arena arena;
    private final Random random = new Random();

    private Estado estado = Estado.ESPERANDO;
    private Fase fase;
    private BukkitTask task;
    private long tickCount;

    /** Everyone inside the arena: waiting, alive or spectating. */
    private final Set<UUID> players = new LinkedHashSet<>();
    private final Set<UUID> alive = new LinkedHashSet<>();
    private final Set<UUID> startedWith = new LinkedHashSet<>();
    private final List<UUID> fellThisRound = new ArrayList<>();
    private final Map<UUID, Integer> roundReached = new HashMap<>();
    private final Map<UUID, String> names = new HashMap<>();

    private int countdownLeft;
    private int round;
    private int phaseTicks;
    private int reactionTicks;
    private long startMillis;

    private final Deque<Cambio> queue = new ArrayDeque<>();
    private List<ColorBP> palette = List.of();
    private int[] grid;
    private int target;

    private Melodia melody;
    private int noteIndex;
    private int noteTicks;

    private Item powerup;
    private final Set<UUID> earlyReveal = new HashSet<>();
    private final Set<UUID> extraBlock = new HashSet<>();
    /** Power-ups that act when the color is called: teleport onto it / repaint around you. */
    private final Set<UUID> teleportOnReveal = new HashSet<>();
    private final Set<UUID> repaintOnReveal = new HashSet<>();
    /** Ticks left frozen, and ticks left holding the push stick. */
    private final Map<UUID, Integer> frozen = new HashMap<>();
    private final Map<UUID, Integer> pushStick = new HashMap<>();
    private final Map<UUID, Long> lastPush = new HashMap<>();

    /** Past the last round with several players still alive: the game goes on, faster every round. */
    private boolean suddenDeath;
    private int extraRounds;

    private boolean memoryRound;
    private boolean memoryHidden;
    private int memoryTicks;

    private final BossBar bar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.PINK, BossBar.Overlay.PROGRESS);
    private final Marcador scoreboard;

    Partida(BlockParty plugin, Arena arena) {
        this.plugin = plugin;
        this.arena = arena;
        this.scoreboard = new Marcador(plugin.mensajes().get("marcador.titulo"));
    }

    Estado estado() {
        return estado;
    }

    int playerCount() {
        return players.size();
    }

    boolean isAlive(UUID id) {
        return estado == Estado.JUGANDO && alive.contains(id);
    }

    boolean isActive() {
        return estado == Estado.JUGANDO || estado == Estado.TERMINANDO;
    }

    boolean canJoin() {
        return (estado == Estado.ESPERANDO || estado == Estado.CUENTA_ATRAS)
                && players.size() < arena.maxPlayers(plugin.ajustes());
    }

    // ---------------------------------------------------------------- joining and leaving

    boolean join(Player player) {
        if (!EstadoJugador.save(plugin.getDataFolder(), player, arena.name, plugin.getLogger())) {
            plugin.mensajes().send(player, "error-guardar");
            return false;
        }
        EstadoJugador.prepare(player);
        plugin.giveLeaveItem(player);
        player.teleport(arena.lobby);
        players.add(player.getUniqueId());
        names.put(player.getUniqueId(), player.getName());
        plugin.track(player.getUniqueId(), this);
        scoreboard.show(player);
        if (estado == Estado.CUENTA_ATRAS) {
            player.showBossBar(bar);
        }

        broadcast("entra", Map.of("player", player.getName(), "jugadores", String.valueOf(players.size()),
                "max", String.valueOf(arena.maxPlayers(plugin.ajustes()))));
        int min = arena.minPlayers(plugin.ajustes());
        if (estado == Estado.ESPERANDO && players.size() >= min) {
            startCountdown();
        } else if (estado == Estado.ESPERANDO) {
            broadcast("faltan-jugadores", Map.of("faltan", String.valueOf(min - players.size())));
        }
        if (estado == Estado.CUENTA_ATRAS && players.size() >= arena.maxPlayers(plugin.ajustes())
                && countdownLeft > plugin.ajustes().countdownFull) {
            countdownLeft = plugin.ajustes().countdownFull;
            broadcast("arena-llena", Map.of("segundos", String.valueOf(countdownLeft)));
        }
        updateScoreboard();
        plugin.carteles().update(arena);
        return true;
    }

    /**
     * Removes a player. With {@code restore} they get their things back now; without it
     * (disconnect) they get them back when they connect again.
     */
    void leave(Player player, boolean restore) {
        UUID id = player.getUniqueId();
        if (!players.remove(id)) {
            return;
        }
        boolean wasAlive = alive.remove(id);
        earlyReveal.remove(id);
        extraBlock.remove(id);
        clearPersonalEffects(player);
        plugin.untrack(id);
        scoreboard.hide(player);
        player.hideBossBar(bar);
        if (restore) {
            EstadoJugador.restore(plugin.getDataFolder(), player, arena.exit, plugin.getLogger());
        }
        broadcast("sale", Map.of("player", player.getName()));

        if (estado == Estado.CUENTA_ATRAS && players.size() < arena.minPlayers(plugin.ajustes())) {
            estado = Estado.ESPERANDO;
            hideBarFromAll();
            broadcast("cuenta-atras-cancelada", Map.of());
            stopTaskIfIdle();
        } else if (estado == Estado.JUGANDO && wasAlive) {
            checkEarlyEnd();
        } else if (estado == Estado.JUGANDO && players.isEmpty()) {
            finishWith(List.of());
        }
        updateScoreboard();
        plugin.carteles().update(arena);
    }

    /** During a game: ends it if nobody (or only one, in a real match) is left standing. */
    private void checkEarlyEnd() {
        if (alive.isEmpty()) {
            finishWith(List.of());
        } else if (alive.size() == 1 && startedWith.size() >= 2) {
            finishWith(new ArrayList<>(alive));
        }
    }

    // ---------------------------------------------------------------- task

    private void ensureTask() {
        if (task == null) {
            task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        }
    }

    private void stopTaskIfIdle() {
        if (task != null && estado == Estado.ESPERANDO && queue.isEmpty()) {
            task.cancel();
            task = null;
        }
    }

    private void tick() {
        tickCount++;
        processQueue();
        switch (estado) {
            case CUENTA_ATRAS -> countdownTick();
            case JUGANDO -> {
                checkFalls();
                if (estado == Estado.JUGANDO) {
                    effectsTick();
                    gameTick();
                }
            }
            case TERMINANDO -> {
                if (--phaseTicks <= 0) {
                    finish();
                }
            }
            case RESTAURANDO -> {
                if (queue.isEmpty()) {
                    plugin.arenas().markClean(arena);
                    estado = Estado.ESPERANDO;
                    plugin.carteles().update(arena);
                }
            }
            case ESPERANDO -> stopTaskIfIdle();
        }
        if (tickCount % 20 == 0) {
            updateScoreboard();
        }
    }

    private void processQueue() {
        if (queue.isEmpty() || arena.world() == null) {
            return;
        }
        int budget = plugin.ajustes().blocksPerTick;
        while (budget-- > 0 && !queue.isEmpty()) {
            Cambio change = queue.poll();
            arena.block(change.index()).setBlockData(change.data(), false);
        }
    }

    // ---------------------------------------------------------------- countdown

    private void startCountdown() {
        estado = Estado.CUENTA_ATRAS;
        countdownLeft = players.size() >= arena.maxPlayers(plugin.ajustes())
                ? plugin.ajustes().countdownFull : plugin.ajustes().countdown;
        bar.color(BossBar.Color.GREEN);
        forEachPlayer(p -> p.showBossBar(bar));
        updateCountdownBar();
        broadcast("cuenta-atras-empieza", Map.of("segundos", String.valueOf(countdownLeft)));
        ensureTask();
        plugin.carteles().update(arena);
    }

    private void countdownTick() {
        if (tickCount % 20 != 0) {
            return;
        }
        countdownLeft--;
        if (countdownLeft <= 0) {
            startGame();
            return;
        }
        updateCountdownBar();
        forEachPlayer(p -> p.setLevel(countdownLeft));
        if (countdownLeft <= 5 || countdownLeft == 10) {
            Component main = plugin.mensajes().get("titulo-cuenta-atras", Map.of("segundos", String.valueOf(countdownLeft)));
            forEachPlayer(p -> {
                p.showTitle(title(main, Component.empty(), 0, 900, 100));
                plugin.sound(p, "cuenta-atras", 1f);
            });
        }
    }

    private void updateCountdownBar() {
        bar.name(plugin.mensajes().get("barra-cuenta-atras", Map.of("segundos", String.valueOf(countdownLeft))));
        bar.progress(Math.max(0f, Math.min(1f, countdownLeft / (float) plugin.ajustes().countdown)));
    }

    // ---------------------------------------------------------------- game

    /** Starts now (also used by /bp start). */
    void forceStart() {
        if ((estado == Estado.ESPERANDO || estado == Estado.CUENTA_ATRAS) && !players.isEmpty()) {
            ensureTask();
            startGame();
        }
    }

    private void startGame() {
        estado = Estado.JUGANDO;
        round = 1;
        startMillis = System.currentTimeMillis();
        palette = new ArrayList<>(plugin.ajustes().colors);
        startedWith.clear();
        startedWith.addAll(players);
        alive.clear();
        alive.addAll(players);
        suddenDeath = false;
        extraRounds = 0;
        roundReached.clear();
        plugin.arenas().markDirty(arena);

        Component start = plugin.mensajes().get("titulo-empieza");
        Component startSub = plugin.mensajes().get("subtitulo-empieza");
        forEachPlayer(p -> {
            EstadoJugador.prepare(p);
            plugin.giveLeaveItem(p);
            p.teleport(arena.spawn);
            p.showTitle(title(start, startSub, 100, 1500, 300));
        });
        broadcast("empieza", Map.of("jugadores", String.valueOf(players.size())));
        plugin.carteles().update(arena);
        beginRound();
    }

    private void beginRound() {
        fase = Fase.PINTANDO;
        fellThisRound.clear();
        Ajustes.Patron patron = Patrones.pick(plugin.ajustes().patterns, random);
        grid = Patrones.generate(patron, arena.width(), arena.depth(), palette.size(), random);
        target = grid[random.nextInt(grid.length)];
        for (int i = 0; i < grid.length; i++) {
            queue.add(new Cambio(i, palette.get(grid[i]).data()));
        }
        double memoryChance = arena.memoryChance(plugin.ajustes());
        memoryRound = round >= plugin.ajustes().memoryFromRound && memoryChance > 0
                && random.nextDouble() * 100 < memoryChance;
        memoryHidden = false;
        clearHotbars();
        removePowerup();
    }

    private void gameTick() {
        switch (fase) {
            case PINTANDO -> {
                if (queue.isEmpty()) {
                    if (memoryRound && !memoryHidden) {
                        startMemory();
                    } else {
                        startMusic();
                    }
                }
            }
            case MEMORIA -> {
                phaseTicks--;
                bar.progress(Math.max(0f, phaseTicks / (float) memoryTicks));
                if (phaseTicks % 20 == 0) {
                    bar.name(plugin.mensajes().get("barra-memoria",
                            Map.of("segundos", String.valueOf((phaseTicks + 19) / 20))));
                }
                if (phaseTicks <= 0) {
                    hideFloor();
                }
            }
            case MUSICA -> {
                playMelodyTick();
                phaseTicks--;
                if (phaseTicks == 20) {
                    revealEarly();
                }
                if (phaseTicks <= 0) {
                    reveal();
                }
            }
            case REACCION -> {
                phaseTicks--;
                bar.progress(Math.max(0f, phaseTicks / (float) reactionTicks));
                if (phaseTicks <= 0) {
                    removeOtherColors();
                }
            }
            case QUITANDO -> {
                if (queue.isEmpty()) {
                    fase = Fase.CAYENDO;
                    phaseTicks = (int) Math.round(plugin.ajustes().fallPause * 20);
                }
            }
            case CAYENDO -> {
                if (--phaseTicks <= 0) {
                    endRound();
                }
            }
        }
    }

    /** Memory round: everyone gets a few seconds to learn the floor before it turns grey. */
    private void startMemory() {
        fase = Fase.MEMORIA;
        memoryTicks = Math.max(20, (int) Math.round(plugin.ajustes().memorySeconds * 20));
        phaseTicks = memoryTicks;
        bar.color(BossBar.Color.YELLOW);
        bar.name(plugin.mensajes().get("barra-memoria", Map.of("segundos", String.valueOf((memoryTicks + 19) / 20))));
        bar.progress(1f);
        Component main = plugin.mensajes().get("titulo-memoria");
        Component sub = plugin.mensajes().get("subtitulo-memoria");
        forEachPlayer(p -> {
            p.showBossBar(bar);
            p.showTitle(title(main, sub, 100, memoryTicks * 50, 200));
            plugin.sound(p, "memoria-empieza", 1f);
        });
    }

    /** The colors stay in the grid (they decide who falls); only what is seen turns grey. */
    private void hideFloor() {
        memoryHidden = true;
        BlockData grey = plugin.ajustes().memoryBlock;
        for (int i = 0; i < grid.length; i++) {
            queue.add(new Cambio(i, grey));
        }
        fase = Fase.PINTANDO;
        broadcast("memoria-oculta", Map.of());
        forEachPlayer(p -> plugin.sound(p, "memoria-oculta", 1f));
    }

    private void startMusic() {
        fase = Fase.MUSICA;
        phaseTicks = Math.max(20, (int) Math.round(musicSeconds() * 20));
        List<Melodia> melodies = plugin.ajustes().melodies;
        melody = melodies.get(random.nextInt(melodies.size()));
        noteIndex = 0;
        noteTicks = 0;
        bar.color(BossBar.Color.PINK);
        bar.name(plugin.mensajes().get(suddenDeath ? "barra-musica-muerte-subita" : "barra-musica",
                Map.of("ronda", String.valueOf(round))));
        bar.progress(1f);
        forEachPlayer(p -> p.showBossBar(bar));
        maybeSpawnPowerup();
    }

    private void playMelodyTick() {
        if (--noteTicks > 0) {
            return;
        }
        noteTicks = melody.ticksPerNote();
        float[] step = melody.step(noteIndex++);
        float volume = plugin.ajustes().musicVolume;
        forEachPlayer(p -> {
            for (float pitch : step) {
                plugin.playKey(p, melody.sound(), volume, pitch);
            }
        });
    }

    /** "See the next color 1 second before" power-up. */
    private void revealEarly() {
        ColorBP color = palette.get(target);
        for (UUID id : earlyReveal) {
            Player player = Bukkit.getPlayer(id);
            if (player != null && alive.contains(id)) {
                player.showTitle(title(Component.empty(),
                        plugin.mensajes().get("subtitulo-adelanto", colorPlaceholders(color)), 0, 1200, 0));
                fillHotbar(player, color);
            }
        }
        earlyReveal.clear();
    }

    private void reveal() {
        fase = Fase.REACCION;
        reactionTicks = Math.max(5, (int) Math.round(reactionSeconds() * 20));
        phaseTicks = reactionTicks;
        removePowerup();
        ColorBP color = palette.get(target);
        Map<String, String> placeholders = colorPlaceholders(color);
        Component main = plugin.mensajes().get("titulo-color", placeholders);
        Component sub = plugin.mensajes().get("subtitulo-color", placeholders);
        bar.color(BossBar.Color.WHITE);
        bar.name(plugin.mensajes().get("barra-color", placeholders));
        bar.progress(1f);
        int stayMillis = reactionTicks * 50;
        forEachPlayer(p -> {
            p.showTitle(title(main, sub, 0, stayMillis, 150));
            plugin.sound(p, "parar-musica", 1f);
            if (alive.contains(p.getUniqueId())) {
                fillHotbar(p, color);
            }
        });
        repaintAround();
        teleportToColor();
    }

    /** "Repaint" power-up: the cells around the player become the called color. */
    private void repaintAround() {
        int radius = plugin.ajustes().repaintRadius;
        BlockData data = palette.get(target).data();
        for (UUID id : repaintOnReveal) {
            Player player = Bukkit.getPlayer(id);
            if (player == null || !alive.contains(id)) {
                continue;
            }
            Location at = player.getLocation();
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    int index = arena.indexAt(at.getBlockX() + dx, at.getBlockZ() + dz);
                    if (index >= 0) {
                        grid[index] = target;
                        queue.add(new Cambio(index, data));
                    }
                }
            }
            plugin.sound(player, "repintar", 1f);
            plugin.mensajes().send(player, "potenciador-repintar-usado");
        }
        repaintOnReveal.clear();
    }

    /** "Teleport" power-up: straight onto the nearest cell of the called color. */
    private void teleportToColor() {
        for (UUID id : teleportOnReveal) {
            Player player = Bukkit.getPlayer(id);
            if (player == null || !alive.contains(id)) {
                continue;
            }
            Location at = player.getLocation();
            int best = -1;
            double bestDistance = Double.MAX_VALUE;
            for (int i = 0; i < grid.length; i++) {
                if (grid[i] != target) {
                    continue;
                }
                double dx = arena.minX + i / arena.depth() + 0.5 - at.getX();
                double dz = arena.minZ + i % arena.depth() + 0.5 - at.getZ();
                double distance = dx * dx + dz * dz;
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = i;
                }
            }
            if (best < 0) {
                continue;
            }
            Location destination = new Location(arena.world(), arena.minX + best / arena.depth() + 0.5, arena.y + 1,
                    arena.minZ + best % arena.depth() + 0.5, at.getYaw(), at.getPitch());
            player.getWorld().spawnParticle(org.bukkit.Particle.PORTAL, at.clone().add(0, 1, 0), 30, 0.3, 0.6, 0.3);
            player.teleport(destination);
            player.setVelocity(new Vector(0, 0, 0));
            plugin.sound(player, "teletransporte", 1f);
            plugin.mensajes().send(player, "potenciador-teletransporte-usado");
        }
        teleportOnReveal.clear();
    }

    private void removeOtherColors() {
        fase = Fase.QUITANDO;
        boolean[] keep = new boolean[grid.length];
        for (int i = 0; i < grid.length; i++) {
            keep[i] = grid[i] == target;
        }
        // "Extra block" power-up: the block under the player's feet survives.
        for (UUID id : extraBlock) {
            Player player = Bukkit.getPlayer(id);
            if (player == null || !alive.contains(id)) {
                continue;
            }
            Location feet = player.getLocation();
            int index = arena.indexAt(feet.getBlockX(), feet.getBlockZ());
            if (index >= 0 && feet.getY() >= arena.y && feet.getY() < arena.y + 2.5) {
                keep[index] = true;
                if (grid[index] != target) {
                    queue.add(new Cambio(index, palette.get(target).data()));
                }
                plugin.mensajes().send(player, "potenciador-bloque-usado");
            }
        }
        extraBlock.clear();
        BlockData targetData = palette.get(target).data();
        for (int i = 0; i < grid.length; i++) {
            if (!keep[i]) {
                queue.add(new Cambio(i, AIR));
            } else if (memoryHidden) {
                // Memory round: the cells that stay show their real color again.
                queue.add(new Cambio(i, targetData));
            }
        }
        clearHotbars();
        bar.progress(0f);
        // Anyone not standing over the floor (a wall edge, stairs...) would never fall: out.
        for (UUID id : new ArrayList<>(alive)) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                Location at = player.getLocation();
                if (arena.indexAt(at.getBlockX(), at.getBlockZ()) < 0) {
                    eliminate(player);
                }
            }
        }
    }

    private void endRound() {
        Ajustes ajustes = plugin.ajustes();
        int max = ajustes.maxRounds;
        if (alive.isEmpty()) {
            if (ajustes.tieReplays && startedWith.size() >= 2 && revivable() >= 2
                    && (!suddenDeath || extraRounds < ajustes.suddenMaxExtra)) {
                // Everyone left fell together: nobody wins yet, they all come back.
                reviveTie();
                round++;
                if (suddenDeath) {
                    extraRounds++;
                }
                beginRound();
            } else {
                // Everyone left fell in the same round: they all win.
                finishWith(new ArrayList<>(fellThisRound));
            }
        } else if (alive.size() == 1 && startedWith.size() >= 2) {
            finishWith(new ArrayList<>(alive));
        } else if (round >= max) {
            if (ajustes.suddenDeath && alive.size() >= 2 && extraRounds < ajustes.suddenMaxExtra) {
                if (!suddenDeath) {
                    suddenDeath = true;
                    Component main = plugin.mensajes().get("titulo-muerte-subita");
                    Component sub = plugin.mensajes().get("subtitulo-muerte-subita");
                    forEachPlayer(p -> {
                        p.showTitle(title(main, sub, 100, 2000, 400));
                        plugin.sound(p, "muerte-subita", 1f);
                    });
                }
                extraRounds++;
                round++;
                broadcast("ronda-muerte-subita", Map.of("ronda", String.valueOf(round), "vivos", String.valueOf(alive.size())));
                beginRound();
            } else {
                finishWith(new ArrayList<>(alive));
            }
        } else {
            round++;
            broadcast("ronda-superada", Map.of("ronda", String.valueOf(round), "vivos", String.valueOf(alive.size())));
            beginRound();
        }
    }

    /** Seconds of music this round; in sudden death it keeps going down every extra round. */
    private double musicSeconds() {
        Ajustes ajustes = plugin.ajustes();
        if (!suddenDeath) {
            return ajustes.musicSeconds(round);
        }
        double base = ajustes.musicSeconds(ajustes.maxRounds) - extraRounds * ajustes.suddenMusicStep;
        return Math.max(Math.min(ajustes.suddenMusicMin, ajustes.musicSeconds(ajustes.maxRounds)), base);
    }

    /** Seconds to reach the color; in sudden death it keeps going down every extra round. */
    private double reactionSeconds() {
        Ajustes ajustes = plugin.ajustes();
        if (!suddenDeath) {
            return ajustes.reactionSeconds(round);
        }
        double base = ajustes.reactionSeconds(ajustes.maxRounds) - extraRounds * ajustes.suddenReactionStep;
        return Math.max(Math.min(ajustes.suddenReactionMin, ajustes.reactionSeconds(ajustes.maxRounds)), base);
    }

    /** Players who fell this round and are still in the arena (online). */
    private int revivable() {
        int count = 0;
        for (UUID id : fellThisRound) {
            if (players.contains(id) && Bukkit.getPlayer(id) != null) {
                count++;
            }
        }
        return count;
    }

    /** A tie: everyone who fell this round goes back onto the floor for another round. */
    private void reviveTie() {
        Component main = plugin.mensajes().get("titulo-empate");
        Component sub = plugin.mensajes().get("subtitulo-empate");
        for (UUID id : new ArrayList<>(fellThisRound)) {
            Player player = Bukkit.getPlayer(id);
            if (player == null || !players.contains(id)) {
                continue;
            }
            alive.add(id);
            roundReached.remove(id);
            player.setFallDistance(0f);
            player.teleport(arena.spawn);
        }
        forEachPlayer(p -> p.showTitle(title(main, sub, 100, 1500, 300)));
        broadcast("empate", Map.of("vivos", String.valueOf(alive.size())));
    }

    private void checkFalls() {
        double limit = arena.y - plugin.ajustes().fallDepth;
        for (UUID id : new ArrayList<>(alive)) {
            Player player = Bukkit.getPlayer(id);
            if (player == null) {
                continue;
            }
            Location location = player.getLocation();
            if (location.getY() < limit || !location.getWorld().getName().equals(arena.worldName)) {
                eliminate(player);
            }
        }
    }

    private void eliminate(Player player) {
        UUID id = player.getUniqueId();
        alive.remove(id);
        fellThisRound.add(id);
        roundReached.put(id, round);
        earlyReveal.remove(id);
        extraBlock.remove(id);
        clearPersonalEffects(player);
        player.getInventory().clear();
        plugin.giveLeaveItem(player);
        player.setFallDistance(0f);
        player.teleport(arena.spectator);
        player.showTitle(title(plugin.mensajes().get("titulo-eliminado"),
                plugin.mensajes().get("subtitulo-eliminado", Map.of("ronda", String.valueOf(round))), 100, 2000, 400));
        broadcast("eliminado", Map.of("player", player.getName(), "vivos", String.valueOf(alive.size())));
        forEachPlayer(p -> plugin.sound(p, "eliminado", 1f));
        // The winner is decided at the end of the round (endRound): if the last two fall
        // together, both must count as having fallen in the final round.
    }

    // ---------------------------------------------------------------- power-ups

    private void maybeSpawnPowerup() {
        Ajustes ajustes = plugin.ajustes();
        if (!ajustes.powerupsEnabled || ajustes.powerups.isEmpty() || random.nextDouble() * 100 >= ajustes.powerupChance) {
            return;
        }
        int index = random.nextInt(arena.size());
        Location location = arena.block(index).getLocation().add(0.5, 1.2, 0.5);
        ItemStack stack = new ItemStack(ajustes.powerupMaterial);
        ItemMeta meta = stack.getItemMeta();
        meta.getPersistentDataContainer().set(plugin.powerupKey(), PersistentDataType.STRING, arena.name);
        // A random id stops two power-ups from merging into one stack.
        meta.getPersistentDataContainer().set(plugin.powerupIdKey(), PersistentDataType.STRING, UUID.randomUUID().toString());
        stack.setItemMeta(meta);
        powerup = location.getWorld().dropItem(location, stack, item -> {
            item.setVelocity(new Vector(0, 0, 0));
            item.setPickupDelay(10);
            item.setGlowing(true);
            item.setUnlimitedLifetime(true);
            item.customName(plugin.mensajes().get("potenciador-nombre"));
            item.setCustomNameVisible(true);
        });
        broadcast("potenciador-aparece", Map.of());
        forEachPlayer(p -> plugin.sound(p, "potenciador-aparece", 1f));
    }

    private void removePowerup() {
        if (powerup != null) {
            powerup.remove();
            powerup = null;
        }
    }

    /** Called when an alive player picks up this arena's power-up. */
    void pickUpPowerup(Player player, Item item) {
        item.remove();
        if (item.equals(powerup)) {
            powerup = null;
        }
        if (!alive.contains(player.getUniqueId())) {
            return;
        }
        Ajustes ajustes = plugin.ajustes();
        Ajustes.Potenciador type = pickPowerup(ajustes.powerups);
        plugin.sound(player, "potenciador-coger", 1f);
        switch (type) {
            case VELOCIDAD -> player.addPotionEffect(
                    new PotionEffect(PotionEffectType.SPEED, ajustes.speedSeconds * 20, 1, false, true, true));
            case SUPERSALTO -> player.addPotionEffect(
                    new PotionEffect(PotionEffectType.JUMP_BOOST, ajustes.jumpSeconds * 20, 2, false, true, true));
            case ADELANTO -> earlyReveal.add(player.getUniqueId());
            case CEGUERA -> {
                for (UUID id : alive) {
                    Player other = Bukkit.getPlayer(id);
                    if (other != null && !other.equals(player)) {
                        other.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS,
                                ajustes.blindSeconds * 20, 0, false, false, true));
                        plugin.mensajes().send(other, "potenciador-ceguera-recibida", Map.of("player", player.getName()));
                    }
                }
            }
            case BLOQUE_EXTRA -> extraBlock.add(player.getUniqueId());
            case CONGELAR -> {
                int ticks = (int) Math.round(ajustes.freezeSeconds * 20);
                for (UUID id : alive) {
                    Player other = Bukkit.getPlayer(id);
                    if (other != null && !other.equals(player)) {
                        freeze(other, ticks);
                        plugin.mensajes().send(other, "potenciador-congelar-recibido", Map.of("player", player.getName()));
                    }
                }
            }
            case TELETRANSPORTE -> teleportOnReveal.add(player.getUniqueId());
            case EMPUJE -> givePushStick(player, ajustes.pushSeconds * 20);
            case REPINTAR -> repaintOnReveal.add(player.getUniqueId());
        }
        plugin.mensajes().send(player, "potenciador-" + type.name().toLowerCase(Locale.ROOT).replace('_', '-'));
    }

    // ---------------------------------------------------------------- freeze and push stick

    /** Counts down the frozen players and the push sticks. */
    private void effectsTick() {
        if (!frozen.isEmpty()) {
            for (UUID id : new ArrayList<>(frozen.keySet())) {
                int left = frozen.get(id) - 1;
                Player player = Bukkit.getPlayer(id);
                if (left <= 0 || player == null) {
                    frozen.remove(id);
                    if (player != null) {
                        unfreeze(player);
                    }
                } else {
                    frozen.put(id, left);
                    if (left % 5 == 0) {
                        player.getWorld().spawnParticle(org.bukkit.Particle.SNOWFLAKE,
                                player.getLocation().add(0, 1, 0), 6, 0.3, 0.6, 0.3, 0.01);
                    }
                }
            }
        }
        if (!pushStick.isEmpty()) {
            for (UUID id : new ArrayList<>(pushStick.keySet())) {
                int left = pushStick.get(id) - 1;
                Player player = Bukkit.getPlayer(id);
                if (left <= 0 || player == null) {
                    pushStick.remove(id);
                    if (player != null) {
                        player.getInventory().setItem(pushSlot(), null);
                        plugin.mensajes().send(player, "potenciador-empuje-fin");
                    }
                } else {
                    pushStick.put(id, left);
                }
            }
        }
    }

    private void freeze(Player player, int ticks) {
        UUID id = player.getUniqueId();
        if (!frozen.containsKey(id)) {
            addFreezeModifier(player.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED));
            addFreezeModifier(player.getAttribute(org.bukkit.attribute.Attribute.JUMP_STRENGTH));
        }
        frozen.merge(id, ticks, Math::max);
        player.setFreezeTicks(Math.max(player.getFreezeTicks(), 140));
        plugin.sound(player, "congelar", 1f);
    }

    private void addFreezeModifier(org.bukkit.attribute.AttributeInstance attribute) {
        if (attribute != null && attribute.getModifier(plugin.freezeKey()) == null) {
            // -100%: no walking and no jumping. Transient, so it is never saved with the player.
            attribute.addTransientModifier(new org.bukkit.attribute.AttributeModifier(plugin.freezeKey(), -1,
                    org.bukkit.attribute.AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        }
    }

    private void unfreeze(Player player) {
        for (org.bukkit.attribute.Attribute type : List.of(org.bukkit.attribute.Attribute.MOVEMENT_SPEED,
                org.bukkit.attribute.Attribute.JUMP_STRENGTH)) {
            org.bukkit.attribute.AttributeInstance attribute = player.getAttribute(type);
            if (attribute != null) {
                attribute.removeModifier(plugin.freezeKey());
            }
        }
        player.setFreezeTicks(0);
    }

    /** Hotbar slot of the push stick: the first one that isn't the leave item. */
    private int pushSlot() {
        return plugin.leaveItemSlot() == 0 ? 1 : 0;
    }

    private void givePushStick(Player player, int ticks) {
        ItemStack stick = new ItemStack(Material.STICK);
        ItemMeta meta = stick.getItemMeta();
        meta.displayName(plugin.mensajes().get("objeto-empuje"));
        meta.lore(plugin.mensajes().list("objeto-empuje-descripcion", Map.of()));
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(plugin.pushKey(), PersistentDataType.BYTE, (byte) 1);
        stick.setItemMeta(meta);
        player.getInventory().setItem(pushSlot(), stick);
        player.getInventory().setHeldItemSlot(pushSlot());
        pushStick.merge(player.getUniqueId(), ticks, Math::max);
    }

    /**
     * An alive player hits another one with the push stick: no damage, just a strong push.
     * Returns true if it was a push (the normal attack is then cancelled).
     */
    boolean tryPush(Player attacker, Player victim) {
        if (!pushStick.containsKey(attacker.getUniqueId()) || !alive.contains(attacker.getUniqueId())
                || !alive.contains(victim.getUniqueId())) {
            return false;
        }
        ItemStack hand = attacker.getInventory().getItemInMainHand();
        if (!hand.hasItemMeta() || !hand.getItemMeta().getPersistentDataContainer().has(plugin.pushKey())) {
            return false;
        }
        Long last = lastPush.get(attacker.getUniqueId());
        if (last != null && tickCount - last < 10) {
            return true;
        }
        lastPush.put(attacker.getUniqueId(), tickCount);
        Vector direction = victim.getLocation().toVector().subtract(attacker.getLocation().toVector()).setY(0);
        if (direction.lengthSquared() < 1.0E-4) {
            direction = attacker.getLocation().getDirection().setY(0);
        }
        direction.normalize().multiply(plugin.ajustes().pushStrength).setY(0.35);
        victim.setVelocity(direction);
        victim.getWorld().spawnParticle(org.bukkit.Particle.SWEEP_ATTACK, victim.getLocation().add(0, 1, 0), 1);
        plugin.sound(attacker, "empuje", 1f);
        plugin.sound(victim, "empuje", 1f);
        return true;
    }

    /** Removes freeze, push stick and pending power-ups of one player (leaving, falling...). */
    private void clearPersonalEffects(Player player) {
        UUID id = player.getUniqueId();
        if (frozen.remove(id) != null) {
            unfreeze(player);
        }
        if (pushStick.remove(id) != null) {
            player.getInventory().setItem(pushSlot(), null);
        }
        lastPush.remove(id);
        teleportOnReveal.remove(id);
        repaintOnReveal.remove(id);
    }

    private void clearAllEffects() {
        for (UUID id : new ArrayList<>(players)) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                clearPersonalEffects(player);
            }
        }
        frozen.clear();
        pushStick.clear();
        lastPush.clear();
        teleportOnReveal.clear();
        repaintOnReveal.clear();
    }

    private Ajustes.Potenciador pickPowerup(Map<Ajustes.Potenciador, Double> weights) {
        double total = 0;
        for (double weight : weights.values()) {
            total += weight;
        }
        double roll = random.nextDouble() * total;
        for (Map.Entry<Ajustes.Potenciador, Double> entry : weights.entrySet()) {
            roll -= entry.getValue();
            if (roll < 0) {
                return entry.getKey();
            }
        }
        return weights.keySet().iterator().next();
    }

    // ---------------------------------------------------------------- end of the game

    private void finishWith(List<UUID> winners) {
        if (estado != Estado.JUGANDO) {
            return;
        }
        estado = Estado.TERMINANDO;
        phaseTicks = plugin.ajustes().endSeconds * 20;
        clearAllEffects();
        removePowerup();
        clearHotbars();
        hideBarFromAll();
        for (UUID id : alive) {
            roundReached.put(id, round);
        }

        List<String> winnerNames = new ArrayList<>();
        for (UUID id : winners) {
            winnerNames.add(names.getOrDefault(id, "?"));
        }
        String joined = String.join(", ", winnerNames);
        Map<String, String> placeholders = Map.of("ganadores", joined, "ronda", String.valueOf(round),
                "arena", arena.name);
        Component main = winners.isEmpty() ? plugin.mensajes().get("titulo-sin-ganador")
                : plugin.mensajes().get(winners.size() == 1 ? "titulo-ganador" : "titulo-ganadores", placeholders);
        Component sub = plugin.mensajes().get("subtitulo-final", placeholders);
        forEachPlayer(p -> {
            p.showTitle(title(main, sub, 100, plugin.ajustes().endSeconds * 1000 - 500, 400));
            plugin.sound(p, "victoria", 1f);
        });
        if (winners.isEmpty()) {
            broadcast("final-sin-ganador", placeholders);
        } else if (plugin.ajustes().announceGlobally) {
            for (Player online : Bukkit.getOnlinePlayers()) {
                plugin.mensajes().send(online, "final-ganadores-global", placeholders);
            }
        } else {
            broadcast("final-ganadores-global", placeholders);
        }

        giveRewardsAndStats(winners);
        plugin.carteles().update(arena);
    }

    private void giveRewardsAndStats(List<UUID> winners) {
        Ajustes ajustes = plugin.ajustes();
        boolean rewards = startedWith.size() >= ajustes.minPlayersForRewards;
        if (!rewards) {
            broadcast("sin-recompensas", Map.of("minimo", String.valueOf(ajustes.minPlayersForRewards)));
        }
        double perWinner = winners.isEmpty() ? 0
                : ajustes.splitWinnerMoney ? Math.floor(ajustes.winnerMoney * 100 / winners.size()) / 100 : ajustes.winnerMoney;

        for (UUID id : startedWith) {
            String name = names.getOrDefault(id, "?");
            boolean won = winners.contains(id);
            plugin.estadisticas().record(id, name, won, roundReached.getOrDefault(id, round));
            // Only those still in the arena at the end are rewarded (leaving early gives nothing).
            if (!rewards || !players.contains(id)) {
                continue;
            }
            OfflinePlayer offline = Bukkit.getOfflinePlayer(id);
            Player online = offline.getPlayer();
            if (won) {
                plugin.reward(offline, perWinner, ajustes.winnerCommands, name);
                if (online != null && perWinner > 0) {
                    plugin.mensajes().send(online, "recompensa-ganador", Map.of("dinero", plugin.formatMoney(perWinner)));
                }
            }
            plugin.reward(offline, ajustes.participationMoney, ajustes.participationCommands, name);
            if (online != null && ajustes.participationMoney > 0) {
                plugin.mensajes().send(online, "recompensa-participar",
                        Map.of("dinero", plugin.formatMoney(ajustes.participationMoney)));
            }
        }
        plugin.estadisticas().save();
    }

    /** Sends everyone back and puts the original floor back (a little each tick). */
    private void finish() {
        for (UUID id : new ArrayList<>(players)) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                scoreboard.hide(player);
                player.hideBossBar(bar);
                EstadoJugador.restore(plugin.getDataFolder(), player, arena.exit, plugin.getLogger());
            }
            plugin.untrack(id);
        }
        resetRuntime();
        enqueueRestore();
        estado = Estado.RESTAURANDO;
        ensureTask();
        plugin.carteles().update(arena);
    }

    private void resetRuntime() {
        players.clear();
        alive.clear();
        startedWith.clear();
        fellThisRound.clear();
        roundReached.clear();
        names.clear();
        earlyReveal.clear();
        extraBlock.clear();
        frozen.clear();
        pushStick.clear();
        lastPush.clear();
        teleportOnReveal.clear();
        repaintOnReveal.clear();
        memoryRound = false;
        memoryHidden = false;
        suddenDeath = false;
        extraRounds = 0;
        removePowerup();
        round = 0;
        queue.clear();
    }

    private void enqueueRestore() {
        if (arena.backup == null) {
            return;
        }
        for (int i = 0; i < arena.backup.length; i++) {
            queue.add(new Cambio(i, arena.backup[i]));
        }
    }

    /**
     * Stops the game without winners or rewards (/bp stop, disabling or deleting the arena).
     * With {@code now} (server shutdown) the floor and the players are restored immediately.
     */
    void stop(boolean now) {
        if (estado == Estado.ESPERANDO && players.isEmpty() && queue.isEmpty()) {
            return;
        }
        if (!now) {
            broadcast("partida-detenida", Map.of());
        }
        clearAllEffects();
        for (UUID id : new ArrayList<>(players)) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                scoreboard.hide(player);
                player.hideBossBar(bar);
                EstadoJugador.restore(plugin.getDataFolder(), player, arena.exit, plugin.getLogger());
            }
            plugin.untrack(id);
        }
        boolean floorTouched = estado != Estado.ESPERANDO && estado != Estado.CUENTA_ATRAS || !queue.isEmpty();
        resetRuntime();
        if (task != null) {
            task.cancel();
            task = null;
        }
        if (floorTouched) {
            if (now) {
                plugin.arenas().restoreNow(arena);
                plugin.arenas().markClean(arena);
                estado = Estado.ESPERANDO;
            } else {
                enqueueRestore();
                estado = Estado.RESTAURANDO;
                ensureTask();
            }
        } else {
            estado = Estado.ESPERANDO;
        }
        plugin.carteles().update(arena);
    }

    // ---------------------------------------------------------------- helpers

    private void fillHotbar(Player player, ColorBP color) {
        ItemStack item = new ItemStack(color.material());
        ItemMeta meta = item.getItemMeta();
        meta.displayName(plugin.mensajes().get("objeto-color", colorPlaceholders(color)));
        item.setItemMeta(meta);
        int leaveSlot = plugin.leaveItemSlot();
        boolean hasStick = pushStick.containsKey(player.getUniqueId());
        for (int slot = 0; slot < 9; slot++) {
            if (slot != leaveSlot && !(hasStick && slot == pushSlot())) {
                player.getInventory().setItem(slot, item);
            }
        }
    }

    private void clearHotbars() {
        int leaveSlot = plugin.leaveItemSlot();
        for (UUID id : alive) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                boolean hasStick = pushStick.containsKey(id);
                for (int slot = 0; slot < 9; slot++) {
                    if (slot != leaveSlot && !(hasStick && slot == pushSlot())) {
                        player.getInventory().setItem(slot, null);
                    }
                }
            }
        }
    }

    private Map<String, String> colorPlaceholders(ColorBP color) {
        return Map.of("color", color.legacyColor() + color.name(), "nombre", color.name(), "c", color.legacyColor());
    }

    private void hideBarFromAll() {
        forEachPlayer(p -> p.hideBossBar(bar));
    }

    private void forEachPlayer(Consumer<Player> action) {
        for (UUID id : new ArrayList<>(players)) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                action.accept(player);
            }
        }
    }

    private void broadcast(String key, Map<String, String> placeholders) {
        Map<String, String> all = new HashMap<>(placeholders);
        all.putIfAbsent("arena", arena.name);
        forEachPlayer(p -> plugin.mensajes().send(p, key, all));
    }

    private static Title title(Component main, Component sub, int fadeInMillis, int stayMillis, int fadeOutMillis) {
        return Title.title(main, sub, Title.Times.times(Duration.ofMillis(fadeInMillis),
                Duration.ofMillis(Math.max(0, stayMillis)), Duration.ofMillis(fadeOutMillis)));
    }

    private void updateScoreboard() {
        if (players.isEmpty()) {
            return;
        }
        long seconds = estado == Estado.JUGANDO || estado == Estado.TERMINANDO
                ? (System.currentTimeMillis() - startMillis) / 1000 : 0;
        Map<String, String> placeholders = Map.of(
                "arena", arena.name,
                "jugadores", String.valueOf(players.size()),
                "max", String.valueOf(arena.maxPlayers(plugin.ajustes())),
                "min", String.valueOf(arena.minPlayers(plugin.ajustes())),
                "ronda", String.valueOf(round),
                "rondas", suddenDeath ? "∞" : String.valueOf(plugin.ajustes().maxRounds),
                "vivos", String.valueOf(alive.size()),
                "tiempo", String.format("%d:%02d", seconds / 60, seconds % 60),
                "segundos", String.valueOf(countdownLeft));
        String key = switch (estado) {
            case ESPERANDO, RESTAURANDO -> "marcador.esperando";
            case CUENTA_ATRAS -> "marcador.cuenta-atras";
            case JUGANDO, TERMINANDO -> "marcador.jugando";
        };
        scoreboard.lines(plugin.mensajes().list(key, placeholders));
    }
}
