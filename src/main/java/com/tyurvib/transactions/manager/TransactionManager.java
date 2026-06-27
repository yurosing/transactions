package com.tyurvib.transactions.manager;

import com.tcoded.folialib.FoliaLib;
import com.tyurvib.transactions.Transactions;
import com.tyurvib.transactions.model.FilterData;
import com.tyurvib.transactions.model.Transaction;
import com.tyurvib.transactions.model.Type;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Sound;
import org.bukkit.entity.Player;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;


public class TransactionManager {

    private final Transactions plugin;
    private final FoliaLib foliaLib;


    private final ConcurrentMap<UUID, List<Transaction>> transactionCache = new ConcurrentHashMap<>();

    /** UUID тех игроков, чей кеш был полностью загружен из БД. */
    private final Set<UUID> fullyLoaded = ConcurrentHashMap.newKeySet();

    private final ConcurrentMap<UUID, CompletableFuture<List<Transaction>>> loadingFutures = new ConcurrentHashMap<>();

    public final Set<UUID> dirtySettings = ConcurrentHashMap.newKeySet();

    public final Map<UUID, Integer>    playerGmtOffset = new ConcurrentHashMap<>();
    public final Map<UUID, FilterData> playerFilters   = new ConcurrentHashMap<>();
    public final Map<UUID, Boolean>    showBalance     = new ConcurrentHashMap<>();


    public final Map<UUID, Integer>     currentPage        = new ConcurrentHashMap<>();
    public final Map<UUID, String>      searchTargetPlayer = new ConcurrentHashMap<>();
    public final Map<UUID, Transaction> pendingRollback    = new ConcurrentHashMap<>();
    public final Map<UUID, UUID>        rollbackTargetUUID = new ConcurrentHashMap<>();
    public final Map<UUID, String>      rollbackTargetName = new ConcurrentHashMap<>();
    public final Set<UUID>              playerInSearchMode = ConcurrentHashMap.newKeySet();


    public final Set<UUID> shopInProgress = ConcurrentHashMap.newKeySet();
    public final Set<UUID> ecoInProgress  = ConcurrentHashMap.newKeySet();

    public TransactionManager(Transactions plugin) {
        this.plugin   = plugin;
        this.foliaLib = plugin.getFoliaLib();
        // loadPlayerSettings уже ждёт завершения внутри DatabaseManager (join)
        plugin.getDatabaseManager().loadPlayerSettings(playerGmtOffset, playerFilters, showBalance);
        startSaveTask();
    }

    public CompletableFuture<List<Transaction>> getTransactionsAsync(UUID uuid) {
        // Быстрый путь: данные уже полностью загружены из БД
        if (fullyLoaded.contains(uuid)) {
            List<Transaction> cached = transactionCache.get(uuid);
            if (cached != null) return CompletableFuture.completedFuture(cached);
        }

        // Дедупликация: если уже грузим — возвращаем тот же Future
        return loadingFutures.computeIfAbsent(uuid, key ->
                plugin.getDatabaseManager()
                        .loadTransactionsAsync(uuid)           // выполняется в DB-потоке
                        .whenComplete((result, throwable) -> {
                            loadingFutures.remove(uuid);
                            if (throwable != null) {
                                plugin.getLogger().warning(
                                        "Ошибка загрузки транзакций для " + uuid + ": " + throwable.getMessage());
                                return;
                            }
                            if (result != null) {
                                List<Transaction> fresh = Collections.synchronizedList(result);
                                // Если addTransaction() добавил записи до загрузки — переносим их в начало
                                List<Transaction> existing = transactionCache.get(uuid);
                                if (existing != null) {
                                    synchronized (existing) {
                                        for (int i = existing.size() - 1; i >= 0; i--) {
                                            fresh.add(0, existing.get(i));
                                        }
                                        if (fresh.size() > 1000) {
                                            fresh.subList(1000, fresh.size()).clear();
                                        }
                                    }
                                }
                                transactionCache.put(uuid, fresh);
                                fullyLoaded.add(uuid);
                            }
                        })
        );
    }

    // ─── Добавление транзакции ───────────────────────────────────────────────

    public void addTransaction(UUID uuid, Transaction t) {
        if (t.amount < 0 || (t.amount == 0 && t.type != Type.YELLOW)) return;

        // Обновляем кеш только если он уже был загружен из БД,
        // чтобы не создавать неполный список из 1 записи вместо 1000+
        if (fullyLoaded.contains(uuid)) {
            List<Transaction> list = transactionCache.get(uuid);
            if (list != null) {
                synchronized (list) {
                    list.add(0, t); // вставляем в начало (список хранится DESC по времени)
                    if (list.size() > 1000) list.remove(list.size() - 1);
                }
            }
        }

        plugin.getDatabaseManager().queueSaveTransaction(uuid, t);

        Player player = Bukkit.getPlayer(uuid);
        if (player != null) {
            boolean actionbar = plugin.getConfigManager().actionbarNotifications;
            boolean sound = plugin.getConfigManager().soundNotifications;
            if (actionbar || sound) {
                String msg = actionbar ? plugin.getConfigManager().getTranslatedDescription(t) : null;
                Sound sfx = sound ? (t.type == Type.INCOME ? Sound.ENTITY_EXPERIENCE_ORB_PICKUP
                        : t.type == Type.EXPENSE ? Sound.BLOCK_NOTE_BLOCK_BASS
                        : Sound.BLOCK_NOTE_BLOCK_PLING) : null;
                foliaLib.getImpl().runAtEntity(player, task -> {
                    if (msg != null) player.sendActionBar(msg);
                    if (sfx != null) player.playSound(player.getLocation(), sfx, 1.0f, 1.0f);
                });
            }
        }
    }


    public boolean isDirty(UUID uuid) { return dirtySettings.contains(uuid); }
    public void markDirty(UUID uuid)  { dirtySettings.add(uuid); }

    private void startSaveTask() {
        int interval = plugin.getConfigManager().saveIntervalSeconds;
        foliaLib.getScheduler().runTimerAsync(task -> saveDirtyPlayers(), interval, interval, TimeUnit.SECONDS);
        // Evict transaction caches for offline players (loaded via admin GUI) every 2 minutes.
        // Without this, viewed offline players accumulate up to 1000 Transaction objects each, forever.
        foliaLib.getScheduler().runTimerAsync(task -> evictOfflineCaches(), 2, 2, TimeUnit.MINUTES);
    }

    private void evictOfflineCaches() {
        transactionCache.keySet().removeIf(uuid -> Bukkit.getPlayer(uuid) == null);
        fullyLoaded.removeIf(uuid -> Bukkit.getPlayer(uuid) == null);
    }

    /**
     * Async-сохранение грязных настроек.
     * UUID удаляются из dirtySettings ПОСЛЕ подтверждения записи (в DatabaseManager).
     */
    public void saveDirtyPlayers() {
        if (dirtySettings.isEmpty()) return;
        plugin.getDatabaseManager()
                .savePlayerSettings(dirtySettings, playerGmtOffset, playerFilters, showBalance);
    }

    /**
     * Sync-сохранение — вызывается из onDisable, блокирует до завершения.
     */
    public void saveDirtyPlayersSync() {
        if (dirtySettings.isEmpty()) return;
        plugin.getDatabaseManager()
                .savePlayerSettingsSync(dirtySettings, playerGmtOffset, playerFilters, showBalance);
    }

    // ─── Очистка при выходе игрока ───────────────────────────────────────────

    public void onPlayerQuit(UUID uuid) {
        transactionCache.remove(uuid);
        fullyLoaded.remove(uuid);
        loadingFutures.remove(uuid);
        currentPage.remove(uuid);
        searchTargetPlayer.remove(uuid);
        pendingRollback.remove(uuid);
        rollbackTargetUUID.remove(uuid);
        rollbackTargetName.remove(uuid);
        playerInSearchMode.remove(uuid);
        ecoInProgress.remove(uuid);
        shopInProgress.remove(uuid);
    }

    public void clearCache() {
        transactionCache.clear();
        fullyLoaded.clear();
    }

    // ─── Экспорт в TXT ──────────────────────────────────────────────────────

    /**
     * Загружает транзакции игрока и сохраняет в файл.
     * Файловый I/O выполняется в отдельном потоке — ни main, ни DB не блокируются.
     */
    public void downloadTransactionsToTxt(UUID adminUUID, UUID targetUUID, String targetName) {
        Player admin = Bukkit.getPlayer(adminUUID);
        if (admin == null) return;

        getTransactionsAsync(targetUUID).thenAcceptAsync(rawList -> {
            // Snapshot to avoid CME if addTransaction() modifies the list concurrently
            List<Transaction> list;
            synchronized (rawList) { list = new ArrayList<>(rawList); }

            if (list.isEmpty()) {
                foliaLib.getScheduler().runNextTick(t -> admin.sendMessage("§cNo transactions found."));
                return;
            }

            File folder = new File(plugin.getDataFolder(), "downloads");
            folder.mkdirs();

            String safeName = targetName.replaceAll("[^a-zA-Z0-9_\\-]", "_");
            File file = new File(folder, safeName + "_transactions.txt");

            int offset = playerGmtOffset.getOrDefault(adminUUID, plugin.getConfigManager().defaultGmtOffset);
            SimpleDateFormat sdf = new SimpleDateFormat("dd.MM.yyyy HH:mm");
            sdf.setTimeZone(TimeZone.getTimeZone("GMT" + (offset >= 0 ? "+" : "") + offset));


            try (BufferedWriter writer = new BufferedWriter(new FileWriter(file))) {
                writer.write("Transactions for: " + targetName);
                writer.newLine();
                writer.newLine();
                for (int i = list.size() - 1; i >= 0; i--) {
                    Transaction t = list.get(i);
                    String desc = ChatColor.stripColor(
                            plugin.getConfigManager().getTranslatedDescription(t));
                    writer.write(String.format("[%s] %s", sdf.format(new Date(t.timestamp)), desc));
                    writer.newLine();
                }
                foliaLib.getScheduler().runNextTick(t ->
                        admin.sendMessage("§aSaved to " + file.getAbsolutePath()));
            } catch (IOException e) {
                plugin.getLogger().warning("Ошибка записи файла транзакций: " + e.getMessage());
                foliaLib.getScheduler().runNextTick(t ->
                        admin.sendMessage("§cFailed to save transactions to file."));
            }
        }).exceptionally(ex -> {
            plugin.getLogger().warning("Ошибка при скачивании транзакций для " + targetUUID + ": " + ex.getMessage());
            foliaLib.getScheduler().runNextTick(t ->
                    admin.sendMessage("§cAn error occurred while downloading transactions."));
            return null;
        });
    }


}