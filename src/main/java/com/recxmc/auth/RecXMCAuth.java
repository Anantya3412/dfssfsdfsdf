package com.recxmc.auth;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.mindrot.jbcrypt.BCrypt;

import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class RecXMCAuth extends JavaPlugin implements Listener {
    private Connection database;
    private final Set<UUID> authenticated = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> attempts = new ConcurrentHashMap<>();
    private final Map<UUID, String> pendingIp = new ConcurrentHashMap<>();

    @Override public void onEnable() {
        saveDefaultConfig();
        try {
            File db = new File(getDataFolder(), "accounts.db");
            getDataFolder().mkdirs();
            database = DriverManager.getConnection("jdbc:sqlite:" + db.getAbsolutePath());
            try (Statement st = database.createStatement()) {
                st.executeUpdate("CREATE TABLE IF NOT EXISTS accounts (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, password_hash TEXT NOT NULL, last_ip TEXT)");
            }
        } catch (SQLException ex) {
            getLogger().severe("Could not open SQLite database: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        for (Player player : Bukkit.getOnlinePlayers()) beginAuth(player);
        getLogger().info("RecXMCAuth enabled. Premium verification must be handled by online-mode or FastLogin.");
    }

    @Override public void onDisable() {
        if (database != null) try { database.close(); } catch (SQLException ignored) {}
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        authenticated.remove(p.getUniqueId());
        Bukkit.getScheduler().runTask(this, () -> beginAuth(p));
    }

    private void beginAuth(Player p) {
        if (!p.isOnline()) return;
        String ip = p.getAddress() == null ? "" : p.getAddress().getAddress().getHostAddress();
        pendingIp.put(p.getUniqueId(), ip);
        if (getConfig().getBoolean("ip-session.enabled", true) && hasValidIpSession(p.getUniqueId(), ip)) {
            authenticated.add(p.getUniqueId());
            p.sendMessage(Component.text("You were authenticated using your remembered IP session.", NamedTextColor.GREEN));
            return;
        }
        showDialog(p);
    }

    private boolean hasValidIpSession(UUID uuid, String ip) {
        try (PreparedStatement ps = database.prepareStatement("SELECT last_ip FROM accounts WHERE uuid=?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) { return rs.next() && !ip.isBlank() && ip.equals(rs.getString(1)); }
        } catch (SQLException ex) { getLogger().warning(ex.getMessage()); return false; }
    }

    private boolean isRegistered(UUID uuid) {
        try (PreparedStatement ps = database.prepareStatement("SELECT 1 FROM accounts WHERE uuid=?")) {
            ps.setString(1, uuid.toString()); try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        } catch (SQLException ex) { getLogger().warning(ex.getMessage()); return false; }
    }

    private void showDialog(Player p) {
        if (!p.isOnline() || authenticated.contains(p.getUniqueId())) return;
        boolean registered = isRegistered(p.getUniqueId());
        String inputKey = "password";
        List<DialogInput> inputs = new ArrayList<>();
        inputs.add(DialogInput.text(inputKey, Component.text("Password", NamedTextColor.AQUA))
                .width(300).labelVisible(true).maxLength(72).build());
        if (!registered) inputs.add(DialogInput.text("confirm", Component.text("Confirm Password", NamedTextColor.AQUA))
                .width(300).labelVisible(true).maxLength(72).build());

        Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(Component.text("RecXMC", TextColor.color(0x38BDF8)))
                .canCloseWithEscape(false)
                .body(List.of(io.papermc.paper.registry.data.dialog.body.DialogBody.plainMessage(
                    Component.text(registered ? "Welcome Back!\nLogin to your account to continue your adventure." : "Create Your Account\nRegister to join RecXMC and begin your adventure!", NamedTextColor.GRAY))))
                .inputs(inputs).build())
            .type(DialogType.confirmation(
                ActionButton.builder(Component.text(registered ? "LOGIN" : "REGISTER", NamedTextColor.GREEN))
                    .action(DialogAction.customClick((view, audience) -> {
                        if (!(audience instanceof Player player)) return;
                        String password = view.getText("password");
                        String confirm = registered ? password : view.getText("confirm");
                        handleSubmit(player, password, confirm, registered);
                    }, net.kyori.adventure.text.event.ClickCallback.Options.builder().uses(1).build()))
                    .build(),
                ActionButton.builder(Component.text("CANCEL", NamedTextColor.RED))
                    .action(DialogAction.customClick((view, audience) -> {
                        if (audience instanceof Player player) player.kick(Component.text("Authentication is required to join RecXMC.", NamedTextColor.RED));
                    }, net.kyori.adventure.text.event.ClickCallback.Options.builder().uses(1).build()))
                    .build())));
        p.showDialog(dialog);
    }

    private void handleSubmit(Player p, String password, String confirm, boolean registered) {
        if (password == null || password.length() < 8 || password.length() > 72) {
            p.sendMessage(Component.text("Password must be between 8 and 72 characters.", NamedTextColor.RED));
            showDialog(p); return;
        }
        if (!registered && !password.equals(confirm)) {
            p.sendMessage(Component.text("Passwords do not match. Try again.", NamedTextColor.RED));
            showDialog(p); return;
        }
        UUID uuid = p.getUniqueId();
        try {
            if (registered) {
                try (PreparedStatement ps = database.prepareStatement("SELECT password_hash FROM accounts WHERE uuid=?")) {
                    ps.setString(1, uuid.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next() || !BCrypt.checkpw(password, rs.getString(1))) {
                            failed(p); return;
                        }
                    }
                }
            } else {
                try (PreparedStatement ps = database.prepareStatement("INSERT INTO accounts(uuid,name,password_hash,last_ip) VALUES(?,?,?,?)")) {
                    ps.setString(1, uuid.toString()); ps.setString(2, p.getName());
                    ps.setString(3, BCrypt.hashpw(password, BCrypt.gensalt(12)));
                    ps.setString(4, pendingIp.getOrDefault(uuid, "")); ps.executeUpdate();
                }
            }
            authenticated.add(uuid);
            attempts.remove(uuid);
            p.closeDialog();
            p.sendMessage(Component.text(registered ? "Successfully logged in. Welcome to RecXMC!" : "Registration successful! Welcome to RecXMC!", NamedTextColor.GREEN));
        } catch (SQLException ex) {
            getLogger().warning("Authentication database error: " + ex.getMessage());
            p.sendMessage(Component.text("Authentication error. Please try again.", NamedTextColor.RED));
            showDialog(p);
        }
    }

    private void failed(Player p) {
        int count = attempts.merge(p.getUniqueId(), 1, Integer::sum);
        if (count >= getConfig().getInt("security.max-attempts", 5)) {
            p.kick(Component.text("Too many failed login attempts.", NamedTextColor.RED));
        } else {
            p.sendMessage(Component.text("Incorrect password. Attempt " + count + "/" + getConfig().getInt("security.max-attempts", 5), NamedTextColor.RED));
            showDialog(p);
        }
    }

    private boolean locked(Player p) { return !authenticated.contains(p.getUniqueId()); }
    @EventHandler public void onMove(PlayerMoveEvent e) { if (locked(e.getPlayer()) && e.getTo() != null && (e.getFrom().getX()!=e.getTo().getX() || e.getFrom().getY()!=e.getTo().getY() || e.getFrom().getZ()!=e.getTo().getZ())) e.setTo(e.getFrom()); }
    @EventHandler public void onChat(AsyncPlayerChatEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onCommand(PlayerCommandPreprocessEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onInteract(PlayerInteractEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onDrop(PlayerDropItemEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onPickup(PlayerAttemptPickupItemEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onDamage(org.bukkit.event.entity.EntityDamageEvent e) { if (e.getEntity() instanceof Player p && locked(p)) e.setCancelled(true); }
    @EventHandler public void onTarget(org.bukkit.event.entity.EntityTargetEvent e) { if (e.getTarget() instanceof Player p && locked(p)) e.setCancelled(true); }
    @EventHandler public void onInventory(org.bukkit.event.inventory.InventoryOpenEvent e) { if (e.getPlayer() instanceof Player p && locked(p)) e.setCancelled(true); }
    @EventHandler public void onSwap(PlayerSwapHandItemsEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onQuit(PlayerQuitEvent e) { authenticated.remove(e.getPlayer().getUniqueId()); attempts.remove(e.getPlayer().getUniqueId()); pendingIp.remove(e.getPlayer().getUniqueId()); }
}
