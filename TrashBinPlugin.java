package me.apoy.trash;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;

public class TrashBinPlugin extends JavaPlugin implements Listener {

    private Inventory trash;
    private long clearIntervalTicks;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        clearIntervalTicks = Math.max(20L, getConfig().getLong("clear-interval-seconds", 300) * 20L);
        trash = Bukkit.createInventory(null, 54, color("&8[&6垃圾桶&8] &7被清理的掉落物"));
        getServer().getPluginManager().registerEvents(this, this);
        // 每 5 分鐘清空（與 ClearLag 清理週期同步概念）
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            boolean hadItems = !trash.isEmpty();
            trash.clear();
            if (hadItems) {
                Bukkit.broadcastMessage(prefix() + "垃圾桶已清空。");
            }
        }, clearIntervalTicks, clearIntervalTicks);
        getLogger().info("TrashBin enabled.");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityRemove(EntityRemoveEvent event) {
        if (!(event.getEntity() instanceof Item item)) return;
        EntityRemoveEvent.Cause cause = event.getCause();
        // PLUGIN = ClearLag 等插件清除；DESPAWN = 自然消失；DISCARD = 被丟棄移除
        // PICKUP（被撿起）、MERGE（合併）等不收集
        if (cause != EntityRemoveEvent.Cause.PLUGIN
                && cause != EntityRemoveEvent.Cause.DESPAWN
                && cause != EntityRemoveEvent.Cause.DISCARD) {
            return;
        }
        ItemStack stack = item.getItemStack();
        if (stack == null || stack.getType().isAir()) return;
        collect(stack.clone());
    }

    private void collect(ItemStack stack) {
        HashMap<Integer, ItemStack> leftover = trash.addItem(stack);
        if (leftover.isEmpty()) return;
        // 滿了：丟棄最舊的（第一個非空格）再試一次
        for (int i = 0; i < trash.getSize(); i++) {
            if (trash.getItem(i) != null) {
                trash.setItem(i, null);
                break;
            }
        }
        trash.addItem(leftover.values().iterator().next());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(prefix() + "只有玩家可以使用垃圾桶。");
            return true;
        }
        player.openInventory(trash);
        return true;
    }

    private String prefix() {
        return color("&8[&6小幫手&8] &7");
    }

    private String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }
}
