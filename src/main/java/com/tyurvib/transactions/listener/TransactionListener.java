package com.tyurvib.transactions.listener;

import com.djrapitops.vaultevents.events.economy.PlayerDepositEvent;
import com.djrapitops.vaultevents.events.economy.PlayerWithdrawEvent;
import com.tyurvib.transactions.Transactions;
import com.tyurvib.transactions.manager.TransactionManager;
import com.tyurvib.transactions.model.FilterData;
import com.tyurvib.transactions.model.FilterType;
import com.tyurvib.transactions.model.TimePeriod;
import com.tyurvib.transactions.model.Transaction;
import com.tyurvib.transactions.model.Type;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.server.ServerCommandEvent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public class TransactionListener implements Listener {

    private final Transactions plugin;
    private String cachedMainTitle;
    private String cachedFilterTitle;
    private String cachedRollbackTitle;

    public TransactionListener(Transactions plugin) {
        this.plugin = plugin;
        refreshTitleCache();
    }

    public void refreshTitleCache() {
        cachedMainTitle    = ChatColor.stripColor(plugin.getConfigManager().getTranslation("gui-title"));
        cachedFilterTitle  = ChatColor.stripColor(plugin.getConfigManager().getTranslation("filter-gui-title"));
        cachedRollbackTitle = ChatColor.stripColor(plugin.getConfigManager().getTranslation("rollback-confirm-title"));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (e.getPlayer().hasPermission("transactions.admin") && plugin.getUpdater() != null && plugin.getUpdater().isUpdateAvailable()) {
            e.getPlayer().sendMessage(plugin.getConfigManager().getTranslation("update-available",
                    e.getPlayer().getName(),
                    plugin.getUpdater().getLatestVersion(),
                    "https://modrinth.com/plugin/transactions"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player player)) return;
        if (e.getCurrentItem() == null) return;

        String strippedTitle = ChatColor.stripColor(e.getView().getTitle());

        if (!strippedTitle.contains(cachedMainTitle) && !strippedTitle.contains(cachedFilterTitle) && !strippedTitle.contains(cachedRollbackTitle)) return;
        e.setCancelled(true);

        TransactionManager tm = plugin.getTransactionManager();
        UUID targetUUID = tm.rollbackTargetUUID.getOrDefault(player.getUniqueId(), player.getUniqueId());
        String targetName = tm.searchTargetPlayer.getOrDefault(player.getUniqueId(), player.getName());
        int page = tm.currentPage.getOrDefault(player.getUniqueId(), 0);
        int slot = e.getSlot();

        if (strippedTitle.contains(cachedFilterTitle)) {
            FilterData fd = tm.playerFilters.computeIfAbsent(player.getUniqueId(), k -> new FilterData());
            if (slot == 1) fd.filterType = FilterType.ALL;
            else if (slot == 2) fd.filterType = FilterType.INCOME;
            else if (slot == 3) fd.filterType = FilterType.EXPENSE;
            else if (slot == 5) fd.filterType = FilterType.PAY;
            else if (slot == 6) fd.filterType = FilterType.OTHER;

            tm.markDirty(player.getUniqueId());
            plugin.getGuiManager().openGUI(player, 0, targetUUID, targetName);
            return;
        }

        if (strippedTitle.contains(cachedRollbackTitle)) {
            if (slot == 11) {
                Transaction t = tm.pendingRollback.get(player.getUniqueId());
                if (t != null) {
                    performRollback(player, t, targetUUID, tm.rollbackTargetName.getOrDefault(player.getUniqueId(), targetName));
                    tm.pendingRollback.remove(player.getUniqueId());
                }
            } else if (slot == 15) {
                plugin.getGuiManager().openGUI(player, page, targetUUID, targetName);
            }
            return;
        }

        if (e.getCurrentItem().getType() == Material.ARROW) {
            String name = ChatColor.stripColor(e.getCurrentItem().getItemMeta().getDisplayName());
            if (name.contains(ChatColor.stripColor(plugin.getConfigManager().getTranslation("prev-button")))) {
                if (page > 0) plugin.getGuiManager().openGUI(player, page - 1, targetUUID, targetName);
            } else if (name.contains(ChatColor.stripColor(plugin.getConfigManager().getTranslation("next-button")))) {
                plugin.getGuiManager().openGUI(player, page + 1, targetUUID, targetName);
            }
            return;
        }

        if (slot == 48) {
            plugin.getGuiManager().openFilterGUI(player);
            return;
        }

        if (slot == 46 && player.hasPermission("transactions.download")) {
            plugin.getTransactionManager().downloadTransactionsToTxt(
                    player.getUniqueId(), targetUUID, targetName);
            return;
        }

        if (slot == 50) {
            if (player.getUniqueId().equals(targetUUID) || player.hasPermission("transactions.view.others")) {
                tm.playerInSearchMode.add(player.getUniqueId());
                player.closeInventory();
                player.sendMessage("§e" + plugin.getConfigManager().getTranslation("enter-player-name"));
            }
            return;
        }

        if (e.getClick().isRightClick() && player.hasPermission("transactions.rollback")) {
            FilterData filter = tm.playerFilters.computeIfAbsent(player.getUniqueId(), k -> new FilterData());
            // Snapshot filter state before entering async
            FilterType filterType = filter.filterType;
            TimePeriod timePeriod = filter.timePeriod;
            tm.getTransactionsAsync(targetUUID).thenAccept(rawList -> {
                List<Transaction> snapshot;
                synchronized (rawList) { snapshot = new ArrayList<>(rawList); }
                // Apply the same filter as openGUI so slot indices match what the player sees
                long now = System.currentTimeMillis();
                long cutoff = (timePeriod == TimePeriod.LAST_7_DAYS) ? now - TimeUnit.DAYS.toMillis(7)
                        : (timePeriod == TimePeriod.LAST_30_DAYS) ? now - TimeUnit.DAYS.toMillis(30) : 0;
                List<Transaction> filteredList = new ArrayList<>();
                for (Transaction tx : snapshot) {
                    if (timePeriod != TimePeriod.ALL_TIME && tx.timestamp < cutoff) continue;
                    if (filterType == FilterType.ALL
                            || (filterType == FilterType.INCOME && tx.type == Type.INCOME)
                            || (filterType == FilterType.EXPENSE && tx.type == Type.EXPENSE)
                            || (filterType == FilterType.PAY && tx.key.contains("pay"))
                            || (filterType == FilterType.OTHER && !tx.key.contains("pay"))) {
                        filteredList.add(tx);
                    }
                }
                int index = slot + (page * 45);
                if (index >= 0 && index < filteredList.size()) {
                    Transaction t = filteredList.get(index);
                    if (t.key.equals("transaction-pay-received") && !t.rolledBack.get()) {
                        plugin.getFoliaLib().getImpl().runAtLocation(player.getLocation(), task -> {
                            plugin.getGuiManager().openRollbackGUI(player, t, targetUUID, targetName);
                        });
                    }
                }
            });
        }
    }

    private void performRollback(Player admin, Transaction t, UUID targetUUID, String targetName) {
        // compareAndSet — атомарная проверка-и-установка: исключает race condition
        // между entity-thread'ами разных Folia-регионов (два админа, один и тот же t)
        if (!t.rolledBack.compareAndSet(false, true)) {
            admin.sendMessage("§c" + plugin.getConfigManager().getTranslation("rollback-already-done"));
            return;
        }

        plugin.getFoliaLib().getImpl().runNextTick(task -> {
            String senderName = (t.params != null && t.params.length > 0 && t.params[0] != null) ? t.params[0] : null;
            if (senderName == null) {
                admin.sendMessage("§cCannot rollback: sender name is unknown.");
                t.rolledBack.set(false);
                return;
            }

            OfflinePlayer sender = Bukkit.getOfflinePlayer(senderName);
            OfflinePlayer receiver = Bukkit.getOfflinePlayer(targetName);
            double amount = t.amount;

            if (!plugin.getEconomy().has(receiver, amount)) {
                admin.sendMessage("§c" + plugin.getConfigManager().getTranslation("rollback-insufficient-funds", targetName));
                t.rolledBack.set(false);
                return;
            }

            double recBalBefore = plugin.getEconomy().getBalance(receiver);
            double senBalBefore = plugin.getEconomy().getBalance(sender);

            EconomyResponse w = plugin.getEconomy().withdrawPlayer(receiver, amount);
            if (!w.transactionSuccess()) {
                t.rolledBack.set(false);
                admin.sendMessage("§cRollback failed: could not withdraw funds from " + targetName + ".");
                return;
            }

            EconomyResponse d = plugin.getEconomy().depositPlayer(sender, amount);
            if (!d.transactionSuccess()) {
                // Компенсация: возвращаем деньги получателю, чтобы не потерять их
                plugin.getEconomy().depositPlayer(receiver, amount);
                t.rolledBack.set(false);
                admin.sendMessage("§cRollback failed: deposit to " + senderName + " failed. Funds have been restored to " + targetName + ".");
                plugin.getLogger().warning("Rollback compensation triggered: returned " + amount + " to " + targetName);
                return;
            }

            plugin.getDatabaseManager().updateRollbackStatus(targetUUID, t.timestamp, t.key, true);

            plugin.getTransactionManager().addTransaction(receiver.getUniqueId(), new Transaction(
                    Type.EXPENSE, "transaction-rollback", amount, recBalBefore, recBalBefore - amount, senderName));

            plugin.getTransactionManager().addTransaction(sender.getUniqueId(), new Transaction(
                    Type.INCOME, "transaction-rollback-received", amount, senBalBefore, senBalBefore + amount, targetName));

            admin.sendMessage("§aRollback successful.");
            plugin.getFoliaLib().getImpl().runAtLocation(admin.getLocation(), t2 -> {
                plugin.getGuiManager().openGUI(admin, 0, targetUUID, targetName);
            });
        });
    }

    @EventHandler
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        if (!plugin.getTransactionManager().playerInSearchMode.remove(p.getUniqueId())) return;

        e.setCancelled(true);
        String searchName = PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        if (searchName.isEmpty()) return;

        TransactionManager tm = plugin.getTransactionManager();
        UUID targetUUID = tm.rollbackTargetUUID.getOrDefault(p.getUniqueId(), p.getUniqueId());
        String targetName = tm.searchTargetPlayer.getOrDefault(p.getUniqueId(), p.getName());
        tm.getTransactionsAsync(targetUUID).thenAccept(all -> {
            List<Transaction> found = all.stream()
                    .filter(t -> java.util.Arrays.stream(t.params)
                            .filter(java.util.Objects::nonNull)
                            .anyMatch(param -> param.equalsIgnoreCase(searchName)))
                    .collect(java.util.stream.Collectors.toList());

            // sendMessage is safe from any thread; openGUI dispatches to entity thread internally.
            // Calling p.getLocation() from an async thread (AsyncPlayerChatEvent) violates
            // Folia thread-safety — runAtLocation is not needed here.
            if (found.isEmpty()) {
                p.sendMessage("§c" + plugin.getConfigManager().getTranslation("no-transactions-found", searchName));
            } else {
                tm.searchTargetPlayer.put(p.getUniqueId(), searchName);
                p.sendMessage("§a" + plugin.getConfigManager().getTranslation("search-success", String.valueOf(found.size())));
            }
            plugin.getGuiManager().openGUI(p, 0, targetUUID, targetName);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        String[] args = e.getMessage().substring(1).split(" ");
        handleEcoCommand(e.getPlayer(), args);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent e) {
        handleEcoCommand(null, e.getCommand().split(" "));
    }

    private void handleEcoCommand(Player sender, String[] args) {
        if (args.length < 2) return;

        String cmd = args[0].toLowerCase();
        if (!cmd.equals("eco") && !cmd.equals("economy") && !cmd.equals("pay") && !cmd.equals("money")) return;

        TransactionManager tm = plugin.getTransactionManager();
        String actorName = (sender != null) ? sender.getName() : "Console";

        if (cmd.equals("pay") && args.length >= 3 && sender != null) {
            String targetName = args[1];
            Player online = findOnlinePlayer(targetName);
            OfflinePlayer target = (online != null) ? online : Bukkit.getOfflinePlayer(targetName);
            if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) return;

            UUID senderId = sender.getUniqueId();
            double senderBalBefore = plugin.getEconomy().getBalance(sender);
            UUID targetId = target.getUniqueId();
            double targetBalBefore = plugin.getEconomy().getBalance(target);

            tm.ecoInProgress.add(senderId);
            tm.ecoInProgress.add(targetId);

            // ✅ было: getGlobalRegionScheduler().runDelayed(plugin, ..., 5L)
            plugin.getFoliaLib().getImpl().runLater(task -> {
                try {
                    double senderBalAfter = plugin.getEconomy().getBalance(sender);
                    double senderDelta = senderBalBefore - senderBalAfter;
                    if (senderDelta > 0.01) {
                        tm.addTransaction(senderId, new Transaction(
                                Type.EXPENSE, "transaction-pay-sent", senderDelta, senderBalBefore, senderBalAfter, target.getName()
                        ));
                    }

                    double targetBalAfter = plugin.getEconomy().getBalance(target);
                    double targetDelta = targetBalAfter - targetBalBefore;
                    if (targetDelta > 0.01) {
                        tm.addTransaction(targetId, new Transaction(
                                Type.INCOME, "transaction-pay-received", targetDelta, targetBalBefore, targetBalAfter, sender.getName()
                        ));
                    }
                } finally {
                    tm.ecoInProgress.remove(senderId);
                    tm.ecoInProgress.remove(targetId);
                }
            }, 5L);
            return;
        }

        if ((cmd.equals("eco") || cmd.equals("economy")) && args.length >= 3) {
            String sub = args[1].toLowerCase();
            // eco reset <player> — 3 аргумента; eco give/take/set <player> <amount> — 4
            if (!sub.equals("reset") && args.length < 4) return;
            String targetName = args[2];
            boolean isSet = sub.equals("set") || sub.equals("reset");
            String key = (sub.equals("give") || sub.equals("add")) ? "transaction-admin-give" : "transaction-admin-take";

            Player online = findOnlinePlayer(targetName);
            OfflinePlayer target = (online != null) ? online : Bukkit.getOfflinePlayer(targetName);
            if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) return;

            UUID tId = target.getUniqueId();
            double balanceBefore = plugin.getEconomy().getBalance(target);
            tm.ecoInProgress.add(tId);

            plugin.getFoliaLib().getImpl().runLater(task -> {
                try {
                    double balanceAfter = plugin.getEconomy().getBalance(target);
                    double delta = balanceAfter - balanceBefore;

                    if (isSet) {
                        tm.addTransaction(tId, new Transaction(
                                Type.YELLOW, "transaction-balance-set", balanceAfter, balanceBefore, balanceAfter, actorName
                        ));
                    } else if (Math.abs(delta) > 0.01) {
                        Type type = (delta > 0) ? Type.INCOME : Type.EXPENSE;
                        tm.addTransaction(tId, new Transaction(
                                type, key, Math.abs(delta), balanceBefore, balanceAfter, actorName
                        ));
                    }
                } finally {
                    tm.ecoInProgress.remove(tId);
                }
            }, 5L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWithdraw(PlayerWithdrawEvent e) {
        if (!plugin.getConfigManager().logExternalTransactions) return;

        UUID uuid = e.getOfflinePlayer().getUniqueId();
        double amount = e.getAmount();
        // Баланс читаем здесь — vault-events стреляет до фактического вычета,
        // поэтому значение является balanceBefore. В runNextTick баланс уже изменён.
        double balanceBefore = plugin.getEconomy().getBalance(e.getOfflinePlayer());

        plugin.getFoliaLib().getImpl().runNextTick(task -> {
            String eventKey = "transaction-external-withdraw";
            if (!isEventEnabled(eventKey)) return;

            TransactionManager tm = plugin.getTransactionManager();
            if (tm.ecoInProgress.contains(uuid) || tm.shopInProgress.contains(uuid)) return;

            if (amount > 0) {
                double balanceAfter = plugin.getEconomy().getBalance(e.getOfflinePlayer());
                plugin.getTransactionManager().addTransaction(uuid,
                        new Transaction(Type.EXPENSE, eventKey, amount, balanceBefore, balanceAfter));
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeposit(PlayerDepositEvent e) {
        if (!plugin.getConfigManager().logExternalTransactions) return;

        UUID uuid = e.getOfflinePlayer().getUniqueId();
        double amount = e.getAmount();
        // Баланс читаем здесь — до пополнения, как balanceBefore.
        double balanceBefore = plugin.getEconomy().getBalance(e.getOfflinePlayer());

        plugin.getFoliaLib().getImpl().runNextTick(task -> {
            String eventKey = "transaction-external-deposit";
            if (!isEventEnabled(eventKey)) return;

            TransactionManager tm = plugin.getTransactionManager();
            if (tm.ecoInProgress.contains(uuid) || tm.shopInProgress.contains(uuid)) return;

            double balanceAfter = plugin.getEconomy().getBalance(e.getOfflinePlayer());
            plugin.getTransactionManager().addTransaction(uuid,
                    new Transaction(Type.INCOME, eventKey, amount, balanceBefore, balanceAfter));
        });
    }



    private boolean isEventEnabled(String key) {
        Map<String, Boolean> events = plugin.getConfigManager().eventEnabled;
        return events.getOrDefault(key, true);
    }

    /**
     * Ищет онлайн-игрока по имени с учётом Geyser/Floodgate:
     * сначала точное совпадение, затем case-insensitive по всем онлайн-игрокам
     * (Bedrock-игроки через Geyser имеют префикс '.' и могут не находиться через getPlayerExact).
     */
    private Player findOnlinePlayer(String name) {
        Player p = Bukkit.getPlayerExact(name);
        if (p != null) return p;
        String lower = name.toLowerCase();
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online.getName().toLowerCase().equals(lower)) return online;
        }
        return null;
    }
    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        UUID uuid = e.getPlayer().getUniqueId();
        TransactionManager tm = plugin.getTransactionManager();
        try {
            if (tm.isDirty(uuid)) {
                // Must use a mutable set — Set.of() is immutable and savePlayerSettingsSync
                // calls removeAll() on it, which throws UnsupportedOperationException.
                Set<UUID> single = new HashSet<>();
                single.add(uuid);
                plugin.getDatabaseManager().savePlayerSettingsSync(
                        single,
                        tm.playerGmtOffset,
                        tm.playerFilters,
                        tm.showBalance
                );
                tm.dirtySettings.remove(uuid);
            }
        } finally {
            // Always clean up session state regardless of save outcome
            tm.onPlayerQuit(uuid);
        }
    }
}