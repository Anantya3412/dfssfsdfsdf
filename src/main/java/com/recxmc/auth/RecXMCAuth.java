package com.recxmc.auth;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import io.papermc.paper.dialog.DialogResponseView;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.mindrot.jbcrypt.BCrypt;

import java.io.File;
import java.io.IOException;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class RecXMCAuth extends JavaPlugin implements Listener {
    private Connection database;
    private final Set<UUID> authenticated = ConcurrentHashMap.newKeySet();
    private final Set<UUID> authenticating = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Location> returnLocations = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> attempts = new ConcurrentHashMap<>();
    private final Map<UUID, FlightState> flightStates = new ConcurrentHashMap<>();

    private record FlightState(boolean allowFlight, boolean flying) {}
    private World authWorld;
    private File playerDataFolder;
    private File locationDataFolder;

    @Override public void onEnable() {
        saveDefaultConfig();
        playerDataFolder = new File(getDataFolder(), "players");
        playerDataFolder.mkdirs();
        locationDataFolder = new File(getDataFolder(), "locations");
        locationDataFolder.mkdirs();
        try { openDatabase(); } catch (SQLException ex) { getLogger().severe("Could not open auth database: " + ex.getMessage()); getServer().getPluginManager().disablePlugin(this); return; }
        createAuthWorld();
        createAuthPlatform();
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("recxmcauth")).setExecutor(this::command);
        Objects.requireNonNull(getCommand("unregister")).setExecutor(this::accountCommand);
        Objects.requireNonNull(getCommand("changepassword")).setExecutor(this::accountCommand);
        for (Player p : Bukkit.getOnlinePlayers()) beginAuthentication(p);
        getLogger().info("RecXMCAuth enabled.");
    }

    @Override public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) if (authenticating.contains(p.getUniqueId())) restoreInventory(p);
        try { if (database != null) database.close(); } catch (SQLException ignored) {}
    }

    private void openDatabase() throws SQLException {
        try { Class.forName("org.sqlite.JDBC"); } catch (ClassNotFoundException ex) { throw new SQLException(ex); }
        database = DriverManager.getConnection("jdbc:sqlite:" + new File(getDataFolder(), "accounts.db").getAbsolutePath());
        try (Statement st = database.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS accounts (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, password_hash TEXT NOT NULL, last_ip TEXT)");
        }
    }

    private void createAuthWorld() {
        String name = getConfig().getString("auth-world.name", "recxmc_auth_void");
        // Older versions created this world in THE_END, which displays the dragon boss bar.
        // Migrate to a fresh NORMAL-dimension void world to avoid that client UI.
        if (name.equalsIgnoreCase("recxmc_auth")) {
            name = "recxmc_auth_void";
            getConfig().set("auth-world.name", name);
            saveConfig();
        }
        World existing = Bukkit.getWorld(name);
        if (existing != null) { authWorld = existing; return; }
        ChunkGenerator empty = new ChunkGenerator() {
            @Override public ChunkData generateChunkData(World world, Random random, int x, int z, BiomeGrid biome) { return createChunkData(world); }
        };
        authWorld = new WorldCreator(name).environment(World.Environment.NORMAL).type(WorldType.NORMAL).generator(empty).generateStructures(false).createWorld();
        if (authWorld != null) {
            authWorld.setGameRule(org.bukkit.GameRule.DO_MOB_SPAWNING, false);
            authWorld.setGameRule(org.bukkit.GameRule.DO_WEATHER_CYCLE, false);
            authWorld.setTime(18000);
            authWorld.setStorm(false);
            authWorld.setThundering(false);
        }
    }

    /**
     * Builds an invisible barrier floor beneath the configured authentication spawn.
     * The platform exists only in the dedicated RecXMC authentication world.
     */
    private void createAuthPlatform() {
        if (authWorld == null || !getConfig().getBoolean("auth-world.platform.enabled", true)) return;

        int radius = Math.max(2, Math.min(64, getConfig().getInt("auth-world.platform.radius", 8)));
        int floorY = (int) Math.floor(getConfig().getDouble("auth-world.spawn.y", 100.0)) - 1;
        int centerX = (int) Math.floor(getConfig().getDouble("auth-world.spawn.x", 0.5));
        int centerZ = (int) Math.floor(getConfig().getDouble("auth-world.spawn.z", 0.5));
        boolean circular = getConfig().getBoolean("auth-world.platform.circular", true);

        if (floorY < authWorld.getMinHeight() || floorY >= authWorld.getMaxHeight()) {
            getLogger().warning("Auth platform Y is outside world height; check auth-world.spawn.y.");
            return;
        }

        int minChunkX = (centerX - radius) >> 4;
        int maxChunkX = (centerX + radius) >> 4;
        int minChunkZ = (centerZ - radius) >> 4;
        int maxChunkZ = (centerZ + radius) >> 4;
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                authWorld.getChunkAt(cx, cz);
            }
        }

        for (int x = centerX - radius; x <= centerX + radius; x++) {
            for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                if (circular && (x - centerX) * (x - centerX) + (z - centerZ) * (z - centerZ) > radius * radius) {
                    continue;
                }
                authWorld.getBlockAt(x, floorY, z).setType(org.bukkit.Material.BARRIER, false);
            }
        }
    }

    private Location authSpawn() {
        if (authWorld == null) createAuthWorld();
        double x = getConfig().getDouble("auth-world.spawn.x", 0.5);
        double y = getConfig().getDouble("auth-world.spawn.y", 100.0);
        double z = getConfig().getDouble("auth-world.spawn.z", 0.5);
        float yaw = (float) getConfig().getDouble("auth-world.spawn.yaw", 0);
        float pitch = (float) getConfig().getDouble("auth-world.spawn.pitch", 0);
        return new Location(authWorld, x, y, z, yaw, pitch);
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        event.joinMessage(null);
        authenticating.add(event.getPlayer().getUniqueId());
        Bukkit.getScheduler().runTaskLater(this, () -> beginAuthentication(event.getPlayer()), 2L);
    }

    private void beginAuthentication(Player player) {
        if (!player.isOnline() || authenticated.contains(player.getUniqueId())) return;
        UUID id = player.getUniqueId();
        Location savedReturnLocation = loadReturnLocation(id);
        if (savedReturnLocation != null) {
            returnLocations.put(id, savedReturnLocation);
        } else {
            returnLocations.remove(id);
        }
        hideInventory(player);
        flightStates.putIfAbsent(id, new FlightState(player.getAllowFlight(), player.isFlying()));
        player.setAllowFlight(true);
        player.setFlying(true);
        player.setInvulnerable(true);
        player.setFoodLevel(20);
        player.setFireTicks(0);
        player.setFallDistance(0);
        createAuthPlatform();
        player.teleport(authSpawn());
        authenticating.add(id);
        if (isIpSessionValid(player)) { finishAuthentication(player); return; }
        showAuthDialog(player);
    }

    private boolean accountExists(UUID id) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement("SELECT 1 FROM accounts WHERE uuid=?")) {
            ps.setString(1, id.toString()); try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    private boolean isIpSessionValid(Player p) {
        if (!getConfig().getBoolean("ip-session.enabled", true) || p.getAddress() == null) return false;
        try (PreparedStatement ps = database.prepareStatement("SELECT last_ip FROM accounts WHERE uuid=?")) {
            ps.setString(1, p.getUniqueId().toString());
            try (ResultSet rs = ps.executeQuery()) { return rs.next() && Objects.equals(rs.getString(1), p.getAddress().getAddress().getHostAddress()); }
        } catch (SQLException ex) { getLogger().warning("IP session lookup failed: " + ex.getMessage()); return false; }
    }

    private void showAuthDialog(Player player) {
        boolean registered;
        try { registered = accountExists(player.getUniqueId()); }
        catch (SQLException ex) { player.kick(Component.text("Authentication database error.", NamedTextColor.RED)); return; }
        List<DialogInput> inputs = new ArrayList<>();
        inputs.add(DialogInput.text("password", Component.text("Password", NamedTextColor.AQUA)).width(300).labelVisible(true).maxLength(72).build());
        if (!registered) inputs.add(DialogInput.text("confirm", Component.text("Confirm Password", NamedTextColor.AQUA)).width(300).labelVisible(true).maxLength(72).build());
        String heading = registered ? "Welcome Back!" : "Create Your Account";
        String description = registered ? "Login to your account to continue your adventure." : "Register to join RecXMC and begin your adventure!";
        ActionButton submitButton = ActionButton.create(
            Component.text(registered ? "LOGIN" : "REGISTER", NamedTextColor.GREEN),
            Component.text("Submit authentication"),
            180,
            DialogAction.customClick((view, audience) -> {
                if (!(audience instanceof Player target) || !target.getUniqueId().equals(player.getUniqueId())) return;
                String password = view.getText("password");
                String confirm = registered ? password : view.getText("confirm");
                Bukkit.getScheduler().runTask(this, () -> processCredentials(target, password, confirm, registered));
            }, ClickCallback.Options.builder().uses(1).build())
        );
        DialogType dialogType = DialogType.multiAction(List.of(submitButton)).build();
        Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(Component.text("RecXMC", TextColor.color(0x38BDF8)))
                .canCloseWithEscape(false)
                .body(List.of(
                    DialogBody.plainMessage(Component.text(heading, NamedTextColor.WHITE)),
                    DialogBody.plainMessage(Component.text(description, NamedTextColor.GRAY))
                ))
                .inputs(inputs)
                .build())
            .type(dialogType));
        player.showDialog(dialog);
    }

    private void processCredentials(Player player, String password, String confirm, boolean login) {
        if (!player.isOnline() || !authenticating.contains(player.getUniqueId())) return;
        if (password == null || password.length() < 6 || password.length() > 72) { player.sendMessage(Component.text("Password must be 6-72 characters.", NamedTextColor.RED)); showAuthDialog(player); return; }
        try {
            if (login) {
                String hash;
                try (PreparedStatement ps = database.prepareStatement("SELECT password_hash FROM accounts WHERE uuid=?")) {
                    ps.setString(1, player.getUniqueId().toString()); try (ResultSet rs = ps.executeQuery()) { if (!rs.next()) { showAuthDialog(player); return; } hash = rs.getString(1); }
                }
                if (!BCrypt.checkpw(password, hash)) {
                    int count = attempts.merge(player.getUniqueId(), 1, Integer::sum);
                    int max = getConfig().getInt("security.max-attempts", 5);
                    if (count >= max) player.kick(Component.text("Too many incorrect passwords.", NamedTextColor.RED));
                    else { player.sendMessage(Component.text("Incorrect password. Attempts: " + count + "/" + max, NamedTextColor.RED)); showAuthDialog(player); }
                    return;
                }
            } else {
                if (confirm == null || !password.equals(confirm)) { player.sendMessage(Component.text("Passwords do not match.", NamedTextColor.RED)); showAuthDialog(player); return; }
                try (PreparedStatement ps = database.prepareStatement("INSERT INTO accounts(uuid,name,password_hash,last_ip) VALUES(?,?,?,?)")) {
                    ps.setString(1, player.getUniqueId().toString()); ps.setString(2, player.getName()); ps.setString(3, BCrypt.hashpw(password, BCrypt.gensalt(12))); ps.setString(4, currentIp(player)); ps.executeUpdate();
                }
            }
            updateIp(player);
            finishAuthentication(player);
        } catch (SQLException ex) { getLogger().severe("Auth database error: " + ex.getMessage()); player.sendMessage(Component.text("Authentication failed due to a database error.", NamedTextColor.RED)); showAuthDialog(player); }
    }

    private String currentIp(Player p) { return p.getAddress() == null ? "" : p.getAddress().getAddress().getHostAddress(); }
    private void updateIp(Player p) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement("UPDATE accounts SET last_ip=?, name=? WHERE uuid=?")) { ps.setString(1, currentIp(p)); ps.setString(2, p.getName()); ps.setString(3, p.getUniqueId().toString()); ps.executeUpdate(); }
    }

    private void finishAuthentication(Player player) {
        UUID id = player.getUniqueId();
        authenticated.add(id); authenticating.remove(id); attempts.remove(id);
        player.closeInventory(); player.closeDialog();
        restoreInventory(player);
        player.setInvulnerable(false); player.setFallDistance(0);
        FlightState oldFlight = flightStates.remove(id);
        if (oldFlight != null) {
            player.setFlying(false);
            player.setAllowFlight(oldFlight.allowFlight());
            if (oldFlight.allowFlight() && oldFlight.flying()) player.setFlying(true);
        }
        Location destination = returnLocations.remove(id);
        World official = Bukkit.getWorld(getConfig().getString("official-world", "world"));
        if (destination == null || destination.getWorld() == null || destination.getWorld().getName().equals(getConfig().getString("auth-world.name", "recxmc_auth_void"))) {
            destination = official == null ? Bukkit.getWorlds().get(0).getSpawnLocation() : official.getSpawnLocation();
        }
        player.teleport(destination);
        player.sendMessage(Component.text("You are now logged in. Welcome to RecXMC!", NamedTextColor.GREEN));
    }

    private File playerFile(UUID id) { return new File(playerDataFolder, id + ".yml"); }
    private void hideInventory(Player p) {
        File file = playerFile(p.getUniqueId());
        if (!file.exists()) {
            YamlConfiguration y = new YamlConfiguration();
            y.set("contents", p.getInventory().getContents()); y.set("armor", p.getInventory().getArmorContents());
            y.set("offhand", p.getInventory().getItemInOffHand()); y.set("location", p.getLocation());
            try { y.save(file); } catch (IOException ex) { getLogger().severe("Could not save inventory for " + p.getName() + ": " + ex.getMessage()); }
        }
        p.getInventory().clear(); p.getInventory().setArmorContents(new ItemStack[4]); p.getInventory().setItemInOffHand(null); p.updateInventory();
    }
    private void restoreInventory(Player p) {
        File file = playerFile(p.getUniqueId()); if (!file.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        p.getInventory().clear();
        p.getInventory().setContents(((List<ItemStack>) y.getList("contents", Collections.emptyList())).toArray(new ItemStack[0]));
        p.getInventory().setArmorContents(((List<ItemStack>) y.getList("armor", Collections.emptyList())).toArray(new ItemStack[0]));
        ItemStack offhand = y.getItemStack("offhand"); p.getInventory().setItemInOffHand(offhand);
        p.updateInventory(); file.delete();
    }

    private File locationFile(UUID id) { return new File(locationDataFolder, id + ".yml"); }
    private Location loadReturnLocation(UUID id) {
        File file = locationFile(id);
        if (!file.exists()) return null;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        String worldName = y.getString("world");
        if (worldName == null) {
            Location legacy = y.getLocation("location");
            if (legacy != null && legacy.getWorld() != null) return legacy;
            return null;
        }
        World world = Bukkit.getWorld(worldName);
        if (world == null || worldName.equals(getConfig().getString("auth-world.name", "recxmc_auth_void"))) return null;
        return new Location(world, y.getDouble("x"), y.getDouble("y"), y.getDouble("z"),
            (float) y.getDouble("yaw"), (float) y.getDouble("pitch"));
    }
    private void saveReturnLocation(Player player) {
        if (player.getWorld().getName().equals(getConfig().getString("auth-world.name", "recxmc_auth_void"))) return;
        YamlConfiguration y = new YamlConfiguration();
        Location loc = player.getLocation();
        y.set("world", loc.getWorld().getName());
        y.set("x", loc.getX()); y.set("y", loc.getY()); y.set("z", loc.getZ());
        y.set("yaw", loc.getYaw()); y.set("pitch", loc.getPitch());
        y.set("location", loc); // retain compatibility with older saved files
        try { y.save(locationFile(player.getUniqueId())); }
        catch (IOException ex) { getLogger().warning("Could not save logout location for " + player.getName() + ": " + ex.getMessage()); }
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        if (authenticated.contains(id)) saveReturnLocation(e.getPlayer());
        if (authenticating.contains(id)) { restoreInventory(e.getPlayer()); }
        if (authenticating.contains(id)) e.setQuitMessage(null);
        FlightState oldFlight = flightStates.remove(id);
        if (oldFlight != null) {
            e.getPlayer().setFlying(false);
            e.getPlayer().setAllowFlight(oldFlight.allowFlight());
        }
        authenticated.remove(id); authenticating.remove(id); attempts.remove(id); returnLocations.remove(id);
    }
    @EventHandler(priority = EventPriority.HIGHEST) public void onMove(PlayerMoveEvent e) {
        if (!authenticating.contains(e.getPlayer().getUniqueId())) return;
        if (e instanceof PlayerTeleportEvent) return;
        if (e.getTo() == null) return;
        Location from = e.getFrom(), to = e.getTo();
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) e.setTo(from);
        if (e.getPlayer().getLocation().getY() < authSpawn().getY() - 5) e.getPlayer().teleport(authSpawn());
    }
    @EventHandler public void onDamage(EntityDamageEvent e) { if (e.getEntity() instanceof Player p && authenticating.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onFood(FoodLevelChangeEvent e) { if (e.getEntity() instanceof Player p && authenticating.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onChat(AsyncPlayerChatEvent e) {
        if (authenticating.contains(e.getPlayer().getUniqueId())) e.setCancelled(true);
        e.getRecipients().removeIf(recipient -> authenticating.contains(recipient.getUniqueId()));
    }
    @EventHandler public void onAdvancement(PlayerAdvancementDoneEvent e) {
        if (authenticating.contains(e.getPlayer().getUniqueId())) e.message(null);
    }
    @EventHandler public void onCommand(PlayerCommandPreprocessEvent e) { if (authenticating.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onBreak(BlockBreakEvent e) { if (authenticating.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onPlace(BlockPlaceEvent e) { if (authenticating.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onInteract(PlayerInteractEvent e) { if (authenticating.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onDrop(PlayerDropItemEvent e) { if (authenticating.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onSwap(PlayerSwapHandItemsEvent e) { if (authenticating.contains(e.getPlayer().getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onPickup(EntityPickupItemEvent e) { if (e.getEntity() instanceof Player p && authenticating.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onInvOpen(InventoryOpenEvent e) { if (e.getPlayer() instanceof Player p && authenticating.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onInvClick(InventoryClickEvent e) { if (e.getWhoClicked() instanceof Player p && authenticating.contains(p.getUniqueId())) e.setCancelled(true); }
    @EventHandler public void onInvDrag(InventoryDragEvent e) { if (e.getWhoClicked() instanceof Player p && authenticating.contains(p.getUniqueId())) e.setCancelled(true); }

    private boolean accountCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) { sender.sendMessage("Players only."); return true; }
        if (!authenticated.contains(player.getUniqueId()) || authenticating.contains(player.getUniqueId())) {
            player.sendMessage(Component.text("You must be logged in first.", NamedTextColor.RED));
            return true;
        }
        if (label.equalsIgnoreCase("unregister")) showUnregisterDialog(player);
        else showChangePasswordDialog(player);
        return true;
    }

    private void showUnregisterDialog(Player player) {
        DialogInput current = DialogInput.text("current", Component.text("Current Password", NamedTextColor.AQUA))
            .width(300).labelVisible(true).maxLength(72).build();
        ActionButton confirm = ActionButton.create(Component.text("UNREGISTER", NamedTextColor.RED),
            Component.text("Permanently delete your RecXMC account"), 180,
            DialogAction.customClick((view, audience) -> {
                if (!(audience instanceof Player target) || !target.getUniqueId().equals(player.getUniqueId())) return;
                String password = view.getText("current");
                Bukkit.getScheduler().runTask(this, () -> {
                    try (PreparedStatement ps = database.prepareStatement("SELECT password_hash FROM accounts WHERE uuid=?")) {
                        ps.setString(1, target.getUniqueId().toString());
                        try (ResultSet rs = ps.executeQuery()) {
                            if (!rs.next() || password == null || !BCrypt.checkpw(password, rs.getString(1))) {
                                target.sendMessage(Component.text("Incorrect password. Account was not removed.", NamedTextColor.RED)); return;
                            }
                        }
                        try (PreparedStatement delete = database.prepareStatement("DELETE FROM accounts WHERE uuid=?")) {
                            delete.setString(1, target.getUniqueId().toString()); delete.executeUpdate();
                        }
                        target.kick(Component.text("Your RecXMC account was unregistered. Rejoin to register again.", NamedTextColor.YELLOW));
                    } catch (SQLException ex) { getLogger().severe("Unregister failed: " + ex.getMessage()); }
                });
            }, ClickCallback.Options.builder().uses(1).build()));
        Dialog dialog = Dialog.create(builder -> builder.empty().base(DialogBase.builder(Component.text("Unregister RecXMC Account", NamedTextColor.RED))
            .canCloseWithEscape(true).inputs(List.of(current)).build()).type(DialogType.multiAction(List.of(confirm)).build()));
        player.showDialog(dialog);
    }

    private void showChangePasswordDialog(Player player) {
        List<DialogInput> inputs = List.of(
            DialogInput.text("current", Component.text("Current Password", NamedTextColor.AQUA)).width(300).labelVisible(true).maxLength(72).build(),
            DialogInput.text("new", Component.text("New Password", NamedTextColor.AQUA)).width(300).labelVisible(true).maxLength(72).build(),
            DialogInput.text("confirm", Component.text("Confirm New Password", NamedTextColor.AQUA)).width(300).labelVisible(true).maxLength(72).build()
        );
        ActionButton change = ActionButton.create(Component.text("CHANGE PASSWORD", NamedTextColor.GREEN),
            Component.text("Update your account password"), 180,
            DialogAction.customClick((view, audience) -> {
                if (!(audience instanceof Player target) || !target.getUniqueId().equals(player.getUniqueId())) return;
                String current = view.getText("current"), next = view.getText("new"), confirm = view.getText("confirm");
                Bukkit.getScheduler().runTask(this, () -> {
                    if (next == null || next.length() < 6 || next.length() > 72 || !next.equals(confirm)) {
                        target.sendMessage(Component.text("New passwords must match and be 6-72 characters.", NamedTextColor.RED)); return;
                    }
                    try (PreparedStatement ps = database.prepareStatement("SELECT password_hash FROM accounts WHERE uuid=?")) {
                        ps.setString(1, target.getUniqueId().toString());
                        try (ResultSet rs = ps.executeQuery()) {
                            if (!rs.next() || current == null || !BCrypt.checkpw(current, rs.getString(1))) {
                                target.sendMessage(Component.text("Current password is incorrect.", NamedTextColor.RED)); return;
                            }
                        }
                        try (PreparedStatement update = database.prepareStatement("UPDATE accounts SET password_hash=? WHERE uuid=?")) {
                            update.setString(1, BCrypt.hashpw(next, BCrypt.gensalt(12)));
                            update.setString(2, target.getUniqueId().toString()); update.executeUpdate();
                        }
                        target.sendMessage(Component.text("Your password has been changed successfully.", NamedTextColor.GREEN));
                    } catch (SQLException ex) { getLogger().severe("Password change failed: " + ex.getMessage()); }
                });
            }, ClickCallback.Options.builder().uses(1).build()));
        Dialog dialog = Dialog.create(builder -> builder.empty().base(DialogBase.builder(Component.text("Change RecXMC Password", TextColor.color(0x38BDF8)))
            .canCloseWithEscape(true).inputs(inputs).build()).type(DialogType.multiAction(List.of(change)).build()));
        player.showDialog(dialog);
    }

    private boolean command(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("recxmcauth.admin")) { sender.sendMessage(Component.text("No permission.", NamedTextColor.RED)); return true; }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) { reloadConfig(); createAuthWorld(); sender.sendMessage(Component.text("RecXMCAuth config reloaded.", NamedTextColor.GREEN)); return true; }
        if (args.length == 1 && args[0].equalsIgnoreCase("setlocation")) {
            if (!(sender instanceof Player p)) { sender.sendMessage("Only players can use this command."); return true; }
            Location l = p.getLocation(); getConfig().set("auth-world.spawn.x", l.getX()); getConfig().set("auth-world.spawn.y", l.getY()); getConfig().set("auth-world.spawn.z", l.getZ()); getConfig().set("auth-world.spawn.yaw", l.getYaw()); getConfig().set("auth-world.spawn.pitch", l.getPitch()); saveConfig(); sender.sendMessage(Component.text("Authentication spawn saved.", NamedTextColor.GREEN)); return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("gotoauth")) {
            if (!(sender instanceof Player p)) { sender.sendMessage("Only players can use this command."); return true; }
            p.teleport(authSpawn()); sender.sendMessage(Component.text("Teleported to the authentication world.", NamedTextColor.GREEN)); return true;
        }
        sender.sendMessage(Component.text("Usage: /recxmcauth <setlocation|gotoauth|reload>", NamedTextColor.YELLOW)); return true;
    }
}
