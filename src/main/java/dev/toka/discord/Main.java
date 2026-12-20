package dev.toka.discord;

import cn.nukkit.IPlayer;
import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.command.Command;
import cn.nukkit.command.CommandSender;
import cn.nukkit.command.data.CommandParameter;
import cn.nukkit.command.data.CommandParamType;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.HandlerList;
import cn.nukkit.event.Listener;
import cn.nukkit.event.player.PlayerJoinEvent;
import cn.nukkit.plugin.Plugin;
import cn.nukkit.plugin.PluginBase;
import dev.toka.discord.api.DiscordLink;
import dev.toka.discord.chat.DiscordService;
import dev.toka.discord.link.LinkService;
import dev.toka.discord.link.LinkedGroup;
import dev.toka.discord.link.MemberSync;
import dev.toka.discord.link.PendingCodes;
import dev.toka.i18n.Messages;
import dev.toka.storage.Backend;
import dev.toka.storage.DocumentStore;
import dev.toka.storage.StoreConfig;

import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;

public final class Main extends PluginBase implements Listener {

    public static final String PERMISSION_USE = "tokaDiscordLink.use";
    public static final String PERMISSION_ADMIN = "tokaDiscordLink.admin";

    private LinkService links;
    private static volatile Main instance;
    private MemberSync sync;
    private DiscordService service;
    private String disabledReason;
    private Messages messages;
    private AutoCloseable plan;
    private dev.toka.discord.plan.PlanControl planControl;
    private Ui ui = new Ui();
    private boolean reloading;

    public Messages messages() {
        return this.messages;
    }

    /**
     * The links are kept in plugins/tokaDiscordLink/storage/sqlite/ like the other plugins. The folder links/ of an
     * earlier version is copied there once and compared byte by byte; the old folder stays where it is.
     */
    private Path storageDirectory(Backend backend) {
        Path folder = this.getDataFolder().toPath().toAbsolutePath().normalize();
        Path legacy = folder.resolve("links");
        Path target = folder.resolve("storage").resolve(backend.name().toLowerCase(Locale.ROOT));
        if (java.nio.file.Files.exists(target) || backend != Backend.SQLITE
                || !java.nio.file.Files.isRegularFile(legacy.resolve("documents.sqlite"))) {
            return java.nio.file.Files.exists(target) || !java.nio.file.Files.isDirectory(legacy) ? target : legacy;
        }
        Path staging = folder.resolve("storage").resolve(".copy-" + java.util.UUID.randomUUID());
        try {
            java.nio.file.Files.createDirectories(staging);
            try (var files = java.nio.file.Files.list(legacy)) {
                for (Path file : (Iterable<Path>) files::iterator) {
                    if (!java.nio.file.Files.isRegularFile(file) || file.getFileName().toString().equals(".store.lock")) {
                        continue;
                    }
                    Path copy = staging.resolve(file.getFileName());
                    java.nio.file.Files.copy(file, copy);
                    if (java.nio.file.Files.mismatch(file, copy) != -1L) {
                        throw new java.io.IOException("copy differs: " + file.getFileName());
                    }
                }
            }
            java.nio.file.Files.move(staging, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            this.getLogger().info(this.messages.text("log.storageCopied"));
            return target;
        } catch (java.io.IOException | RuntimeException error) {
            this.getLogger().warning(this.messages.text("log.storageCopyFailed", error.getMessage()));
            try (var leftover = java.nio.file.Files.walk(staging)) {
                for (Path file : (Iterable<Path>) leftover.sorted(java.util.Comparator.reverseOrder())::iterator) {
                    java.nio.file.Files.deleteIfExists(file);
                }
            } catch (java.io.IOException | RuntimeException ignored) {
                // the folder with the copy is only a temporary one
            }
            return legacy;
        }
    }

    @Override
    public void onEnable() {
        // A reload runs this again on the same object, so nothing from the last start may be left over
        this.disabledReason = null;
        this.service = null;
        this.links = null;
        this.sync = null;
        this.planControl = null;
        this.ui = new Ui();
        instance = this;
        this.saveDefaultConfig();
        messages = new Messages(this.getClass().getClassLoader(), this.getDataFolder().toPath(), this.getConfig().getString("language", "zh-TW"), line -> this.getLogger().warning(line));
        registerCommand("discord", "tokaDiscordLink.use;tokaDiscordLink.admin", messages.text("registration.discord.description"), messages.text("registration.discord.usage"));
        suggest("discord",
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"menu", "admin"}))},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"help"})), CommandParameter.newType("page", true, CommandParamType.INT)},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"reload"}))},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"info"})), CommandParameter.newType("player", true, CommandParamType.TARGET)},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"status"}))},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"link"})), CommandParameter.newType("code", true, CommandParamType.STRING)},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"link"})), CommandParameter.newType("player", CommandParamType.TARGET), CommandParameter.newType("discord_user_id", CommandParamType.STRING)},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"unlink"})), CommandParameter.newType("player", true, CommandParamType.TARGET)},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"plan"})), CommandParameter.newEnum("plan_action", unique(new String[]{"status"}))},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"plan"})), CommandParameter.newEnum("plan_action", unique(new String[]{"mode"})), CommandParameter.newEnum("mode", unique(new String[]{"auto", "enable", "disable"}))},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"plan"})), CommandParameter.newEnum("plan_action", unique(new String[]{"fields"})), CommandParameter.newType("fields", true, CommandParamType.RAWTEXT)},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"role"})), CommandParameter.newEnum("role_action", true, unique(new String[]{"all", "check", "sync"}))},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"role"})), CommandParameter.newEnum("role_set", unique(new String[]{"set"})), CommandParameter.newType("group", CommandParamType.STRING), CommandParameter.newType("discord_role_id", CommandParamType.STRING)},
                new CommandParameter[]{CommandParameter.newEnum("action", unique(new String[]{"role"})), CommandParameter.newEnum("role_remove", unique(new String[]{"remove"})), CommandParameter.newType("group", CommandParamType.STRING)});

        try {
            Backend backend = Backend.valueOf(this.getConfig().getString("storage.backend", "sqlite").toUpperCase(Locale.ROOT));
            Path directory = this.storageDirectory(backend);
            DocumentStore store = DocumentStore.open(new StoreConfig(backend, directory, 1));
            PendingCodes codes = new PendingCodes(System::currentTimeMillis,
                    this.getConfig().getInt("link.code-ttl-seconds", 600),
                    this.getConfig().getInt("link.max-attempts", 5),
                    this.getConfig().getInt("link.lockout-seconds", 600));
            this.links = new LinkService(store, System::currentTimeMillis, codes);
            this.getLogger().info(this.messages.text("log.linksLoaded", this.links.count()));
        } catch (Exception e) {
            this.getLogger().error(this.messages.text("log.storageOpenFailed"), e);
            this.disabledReason = this.messages.text("status.reason.storage", e.getMessage());
            return;
        }
        if (this.getConfig().getBoolean("linked-group.enabled", true)) {
            LinkedGroup linkedGroup = new LinkedGroup(this, this.getConfig().getString("linked-group.name", "linked"));
            this.links.onChange(linkedGroup::set);
            this.getServer().getScheduler().scheduleDelayedTask(this, () -> linkedGroup.fill(this.links.all().keySet()), 200);
        }
        this.getServer().getPluginManager().registerEvents(new dev.toka.discord.link.BotCommands(this), this);
        DiscordLink.setIdentityResolver(this.links);
        DiscordLink.setLinkImporter((player, discordUserId) -> {
            if (!discordUserId.matches("\\d{15,25}")) {
                return DiscordLink.ImportResult.REJECTED;
            }
            switch (this.links.link(player, discordUserId)) {
                case LINKED:
                    return DiscordLink.ImportResult.IMPORTED;
                case ALREADY_LINKED:
                    return DiscordLink.ImportResult.ALREADY_LINKED;
                case STORAGE_FAILED:
                    return DiscordLink.ImportResult.REJECTED;
                default:
                    return DiscordLink.ImportResult.CONFLICT;
            }
        });
        this.sync = new MemberSync(this, this.links, this.getConfig());
        this.getServer().getPluginManager().registerEvents(this, this);
        this.getServer().getPluginManager().registerEvents(this.ui, this);
        refreshPlan();

        Plugin one = this.getServer().getPluginManager().getPlugin("one");
        if (one != null && one.isEnabled()) {
            // Two bots with the same token would answer every message twice
            this.disabledReason = this.messages.text("status.reason.onePlugin");
        } else if (this.getConfig().getString("token", "").isBlank()) {
            this.disabledReason = this.messages.text("status.reason.noToken");
        } else if (this.getConfig().getString("msg-channel-id", "").isBlank()) {
            this.disabledReason = this.messages.text("status.reason.noMsgChannel");
        }

        if (this.disabledReason != null) {
            this.getLogger().warning(this.messages.text("log.disabled", this.disabledReason));
            return;
        }

        this.service = new DiscordService(this, this.links, this.sync);
        DiscordLink.register(this.service);
        this.service.start(this.getConfig(), !this.reloading);

        this.scheduleSync();
    }

    private void suggest(String name, CommandParameter[]... forms) {
        Command registered = (Command) getCommand(name);
        if (registered == null) return;
        // Built aside and swapped in whole: the network thread encodes the command list at any moment, and a half-built map would leave enum references dangling.
        var rebuiltParams = new java.util.HashMap<String, cn.nukkit.command.data.CommandParameter[]>();
        for (int i = 0; i < forms.length; i++) rebuiltParams.put("choice" + i, forms[i]);
        registered.setCommandParameters(rebuiltParams);
    }

    /** The next round comes at the normal interval, or at the longer one when there is nothing to sync. */
    private void scheduleSync() {
        int base = Math.max(60, this.getConfig().getInt("sync-interval-seconds", 300));
        int idle = Math.max(base, this.getConfig().getInt("sync-interval-idle-seconds", 1800));
        this.getServer().getScheduler().scheduleDelayedTask(this, () -> {
            if (this.service.isReady()) {
                this.sync.syncAll();
            }
            this.scheduleSync();
        }, (this.sync.idle() ? idle : base) * 20);
    }

    @Override
    public void onDisable() {
        this.shutdown(true);
    }

    /** Stops everything that onEnable started; a reload does it without the goodbye message in the Discord channel. */
    private void shutdown(boolean farewell) {
        if (instance == this) instance = null;
        closePlan();
        if (this.service != null) {
            DiscordLink.unregister(this.service);
            this.service.stop(farewell ? this.getConfig() : null);
        }
        DiscordLink.setIdentityResolver(null);
        DiscordLink.setLinkImporter(null);
        if (this.links != null) {
            try {
                this.links.close();
            } catch (Exception e) {
                this.getLogger().warning(this.messages.text("log.linksCloseFailed", e.getMessage()));
            }
        }
    }

    /** Re-reads config.yml and the texts, then starts again; the bot reconnects but does not announce it. */
    private void reload(CommandSender sender) {
        this.shutdown(false);
        this.getServer().getScheduler().cancelTask(this);
        HandlerList.unregisterAll((cn.nukkit.plugin.Plugin) this);
        this.reloadConfig();
        this.reloading = true;
        try {
            this.onEnable();
        } finally {
            this.reloading = false;
        }
        sender.sendMessage(this.messages.text("msg.reloaded"));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (this.links != null) {
            // The last known name is display only; saving it is disk work, so it is off the server thread
            UUID id = event.getPlayer().getUniqueId();
            String name = event.getPlayer().getName();
            this.getServer().getScheduler().scheduleTask(this, () -> this.links.onLogin(id, name), true);
        }
        if (this.links == null || this.service == null || !this.service.isReady()) {
            return;
        }
        UUID player = event.getPlayer().getUniqueId();
        this.links.discordUserOf(player).ifPresent(discord -> this.sync.sync(player, discord));
    }

    // ------------------------------------------------------------------ the /discord command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage(messages.text("entry.description"));
            if (sender instanceof cn.nukkit.Player && (sender.hasPermission(PERMISSION_USE))) sender.sendMessage(messages.text("entry.menu"));
            sender.sendMessage(messages.text("entry.help"));
            if (sender instanceof cn.nukkit.Player && (sender.hasPermission(PERMISSION_ADMIN))) sender.sendMessage(messages.text("entry.admin"));
            return true;
        }
        if(planControl!=null&&planControl.command(sender,args,PERMISSION_ADMIN))return true;
        String sub = args.length == 0 ? "info" : args[0].toLowerCase(Locale.ROOT);
        boolean admin = sender.hasPermission(PERMISSION_ADMIN) || !(sender instanceof Player);
        if (!admin && !sender.hasPermission(PERMISSION_USE)) { sender.sendMessage(this.messages.text("err.noPermissionStatus")); return true; }
        if (sub.equals("menu")) {
            if(args.length!=1){sender.sendMessage(messages.text("entry.help"));return true;}
            if(!sender.hasPermission(PERMISSION_USE)){sender.sendMessage(messages.text("err.noPermissionStatus"));return true;}
            if(sender instanceof Player player)playerWindow(player);else sender.sendMessage(messages.text("entry.playerOnly"));
            return true;
        }
        if (sub.equals("admin")) {
            if(args.length!=1){sender.sendMessage(messages.text("entry.help"));return true;}
            if(!sender.hasPermission(PERMISSION_ADMIN)){sender.sendMessage(messages.text("err.noPermissionStatus"));return true;}
            if(sender instanceof Player player)statusWindow(player);else sender.sendMessage(messages.text("entry.playerOnly"));
            return true;
        }
        if (sub.equals("reload")) {
            if (admin) {
                this.reload(sender);
            } else {
                sender.sendMessage(this.messages.text("err.noPermissionStatus"));
            }
            return true;
        }
        if (this.links == null && !sub.equals("status") && !sub.equals("help")) {
            sender.sendMessage(this.messages.text("err.bindingUnavailable", this.disabledReason));
            return true;
        }

        switch (sub) {
            case "help":
                this.helpPage(sender, admin, args.length > 1 ? args[1] : "");
                return true;
            case "status":
                if (!admin) {
                    sender.sendMessage(this.messages.text("err.noPermissionStatus"));
                    return true;
                }
                if (sender instanceof Player self) {
                    this.statusWindow(self);
                } else {
                    for (String line : this.statusLines()) {
                        sender.sendMessage(line);
                    }
                }
                return true;
            case "role":
                if (!admin) {
                    sender.sendMessage(this.messages.text("err.noPermissionStatus"));
                } else {
                    this.roleCommand(sender, args);
                }
                return true;
            case "link":
                this.link(sender, args, admin);
                return true;
            case "unlink":
                this.unlink(sender, args, admin);
                return true;
            case "info":
                this.info(sender, args, admin);
                return true;
            default:
                sender.sendMessage(this.messages.text("cmd.discord.usage")
                        + (admin ? this.messages.text("cmd.discord.usageAdmin") : ""));
                return true;
        }
    }

    /** Chat help in pages of six lines; the first page is what every player uses, the administrator lines follow. */
    private void helpPage(CommandSender sender, boolean admin, String requested) {
        java.util.List<String> lines = new java.util.ArrayList<>(this.messages.lines("help.discord"));
        lines.remove(0);
        if (admin) {
            lines.addAll(this.messages.lines("help.discordAdmin"));
        }
        int pages = Math.max(1, (lines.size() + 5) / 6);
        int page;
        try {
            page = Integer.parseInt(requested);
        } catch (NumberFormatException first) {
            page = 1;
        }
        page = Math.max(1, Math.min(page, pages));
        sender.sendMessage(this.messages.text("help.head", page, pages));
        for (String line : lines.subList((page - 1) * 6, Math.min(lines.size(), page * 6))) {
            sender.sendMessage(line);
        }
    }

    private java.util.List<String> statusLines() {
        java.util.List<String> lines = new java.util.ArrayList<>();
        String state;
        if (this.service == null) {
            state = this.messages.text("status.disabled", this.disabledReason);
        } else if (this.service.isReady()) {
            state = this.messages.text("status.ready");
        } else if (this.service.getFailure() != null) {
            state = this.messages.text("status.notReady", this.service.getFailure());
        } else {
            state = this.messages.text("status.connecting");
        }
        lines.add(this.messages.text("msg.status.discord", state));
        if (this.service != null && this.service.isReady()) {
            lines.add(this.messages.text("msg.status.msgChannel", this.service.describeChannel(DiscordLink.MSG_CHANNEL)));
            lines.add(this.messages.text("msg.status.cmdChannel", this.service.describeChannel(DiscordLink.CMD_CHANNEL)));
        }
        if (this.links != null) {
            lines.add(this.messages.text("msg.status.linked", String.format(Locale.ROOT, "%,d", this.links.count())));
            lines.add(this.messages.text("msg.status.nickname", this.sync.nicknameMode().name().toLowerCase(Locale.ROOT),
                    this.sync.roleMappings(),
                    this.sync.roleMappings() == 0 ? this.messages.text("status.rolesEmpty") : ""));
        }
        lines.add(this.messages.text("msg.status.permission"));
        return lines;
    }

    /** The status as a window; the buttons run the same link and unlink code as the commands. */
    private boolean requireAdmin(Player player) {
        if (player.hasPermission(PERMISSION_ADMIN)) return true;
        player.sendMessage(this.messages.text("err.noPermissionStatus"));
        return false;
    }

    private boolean playerAccess(Player player, boolean needsBinding) {
        if (!player.hasPermission(PERMISSION_USE) && !player.hasPermission(PERMISSION_ADMIN)) {
            player.sendMessage(messages.text("err.noPermissionStatus")); return false;
        }
        if (needsBinding && links == null) {
            player.sendMessage(messages.text("err.bindingUnavailable", disabledReason)); return false;
        }
        return true;
    }

    private void playerWindow(Player player) {
        if (!playerAccess(player, false)) return;
        String linked = links == null ? null : links.discordUserOf(player.getUniqueId()).orElse(null);
        var window = new cn.nukkit.form.window.FormWindowSimple(messages.text("playerMenu.title"), links == null
                ? messages.text("err.bindingUnavailable", disabledReason)
                : messages.text(linked == null ? "msg.info.notLinked" : "msg.info.linked", linked));
        java.util.List<Runnable> actions = new java.util.ArrayList<>();
        if (links != null && linked == null) {
            window.addButton(Ui.button(messages.text("playerMenu.issue"), null)); actions.add(() -> {
                if (playerAccess(player, true)) link(player, new String[]{"link"}, false);
            });
            window.addButton(Ui.button(messages.text("playerMenu.enter"), null)); actions.add(() -> codeWindow(player));
        }
        if (links != null && linked != null) {
            window.addButton(Ui.button(messages.text("playerMenu.unlink"), null)); actions.add(() -> {
                if (!playerAccess(player, true)) return;
                var confirm = new cn.nukkit.form.window.FormWindowModal(messages.text("playerMenu.unlink"), messages.text("playerMenu.confirm", linked), messages.text("playerMenu.unlink"), messages.text("playerMenu.back"));
                ui.show(player, confirm, r -> {
                    if (!playerAccess(player, true)) return;
                    if (r instanceof cn.nukkit.form.response.FormResponseModal m && m.getClickedButtonId() == 0) {
                        // A confirmation for an old account must not unlink a newly changed binding.
                        if (links.discordUserOf(player.getUniqueId()).filter(linked::equals).isPresent()) unlink(player, new String[]{"unlink"}, false);
                    }
                    playerWindow(player);
                });
            });
        }
        window.addButton(Ui.button(messages.text("playerMenu.guide"), null)); actions.add(() -> {
            if (!playerAccess(player, false)) return;
            var guide = new cn.nukkit.form.window.FormWindowSimple(messages.text("playerMenu.guide"), messages.text("playerMenu.instructions"));
            guide.addButton(Ui.button(messages.text("playerMenu.back"), null));
            ui.show(player, guide, r -> playerWindow(player));
        });
        if (player.hasPermission(PERMISSION_ADMIN)) {
            window.addButton(Ui.button(messages.text("playerMenu.admin"), null)); actions.add(() -> statusWindow(player));
        }
        window.addButton(Ui.button(messages.text("playerMenu.close"), null)); actions.add(() -> {});
        ui.show(player, window, r -> {
            if (!playerAccess(player, false)) return;
            if (r instanceof cn.nukkit.form.response.FormResponseSimple s && s.getClickedButtonId() >= 0 && s.getClickedButtonId() < actions.size()) actions.get(s.getClickedButtonId()).run();
        });
    }

    private void codeWindow(Player player) {
        if (!playerAccess(player, true)) return;
        var window = new cn.nukkit.form.window.FormWindowCustom(messages.text("playerMenu.enter"));
        window.addElement(new cn.nukkit.form.element.ElementInput(messages.text("playerMenu.code"), ""));
        ui.show(player, window, r -> {
            if (!playerAccess(player, true)) return;
            if (r instanceof cn.nukkit.form.response.FormResponseCustom c) {
                String code = c.getInputResponse(0);
                if (code != null && !code.isBlank()) link(player, new String[]{"link", code.trim()}, false);
                playerWindow(player);
            }
        });
    }

    private void statusWindow(Player admin) {
        if (!requireAdmin(admin)) return;
        var window = new cn.nukkit.form.window.FormWindowSimple(this.messages.text("ui.status.title"), String.join("\n", this.statusLines()));
        java.util.List<Runnable> actions = new java.util.ArrayList<>();
        if (this.links != null) {
            window.addButton(Ui.button(this.messages.text("ui.status.link"), "textures/ui/color_plus")); actions.add(() -> linkWindow(admin));
            window.addButton(Ui.button(this.messages.text("ui.status.unlink"), "textures/ui/cancel")); actions.add(() -> unlinkWindow(admin));
        }
        if (this.sync != null) {
            window.addButton(Ui.button(this.messages.text("ui.role.button"), "textures/ui/dressing_room_customization")); actions.add(() -> roleWindow(admin));
        }
        window.addButton(new cn.nukkit.form.element.ElementButton(this.messages.text("ui.status.close"))); actions.add(() -> {});
        this.ui.show(admin, window, answer -> {
            if (!requireAdmin(admin)) return;
            int id = ((cn.nukkit.form.response.FormResponseSimple) answer).getClickedButtonId();
            if (id >= 0 && id < actions.size()) actions.get(id).run();
        });
    }
    // ------------------------------------------------------------------ group -> Discord role mapping

    /** Writes the mapping back into config.yml, keeping every comment: only the lines of the {@code roles:} block are replaced. */
    private void saveRoles() {
        java.nio.file.Path file = this.getDataFolder().toPath().resolve("config.yml");
        try {
            java.util.List<String> lines = new java.util.ArrayList<>(java.nio.file.Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8));
            int start = -1;
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).startsWith("roles:")) {
                    start = i;
                    break;
                }
            }
            if (start < 0) {
                return;
            }
            int end = start + 1;
            while (end < lines.size() && (lines.get(end).startsWith(" ") || lines.get(end).startsWith("\t"))) {
                end++;
            }
            java.util.List<String> block = new java.util.ArrayList<>();
            var mapped = this.sync.roles();
            if (mapped.isEmpty()) {
                block.add("roles: {}");
            } else {
                block.add("roles:");
                mapped.forEach((group, role) -> block.add("  " + group + ": \"" + role + "\""));
            }
            lines.subList(start, end).clear();
            lines.addAll(start, block);
            java.nio.file.Files.write(file, lines, java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException failed) {
            this.getLogger().warning(this.messages.text("role.saveFailed", String.valueOf(failed.getMessage())));
        }
    }

    private void roleCommand(CommandSender sender, String[] args) {
        String action = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "list";
        switch (action) {
            case "set" -> {
                if (args.length < 4) {
                    sender.sendMessage(this.messages.text("role.usage"));
                } else {
                    sender.sendMessage(this.setRole(args[2].toLowerCase(Locale.ROOT), args[3].trim()));
                }
            }
            case "remove" -> {
                if (args.length < 3) {
                    sender.sendMessage(this.messages.text("role.usage"));
                } else {
                    sender.sendMessage(this.removeRole(args[2].toLowerCase(Locale.ROOT)));
                }
            }
            case "check" -> {
                sender.sendMessage(this.messages.text("role.checking", this.sync.accounts()));
                this.sync.check(difference -> sender.sendMessage(this.messages.text("role.difference", difference[0], difference[1],
                        this.messages.text(Boolean.parseBoolean(difference[2]) ? "role.gameOnly" : "role.discordOnly"))),
                        report -> sender.sendMessage(this.messages.text("role.checked", report.accounts.get(), report.differences.get(),
                                report.unknownGroups.get(), report.notFound.get())));
            }
            case "all" -> this.sync.guildRoles().forEach((id, name) -> sender.sendMessage(this.messages.text("role.line", name, id)));
            case "sync" -> {
                int accounts = this.sync.accounts();
                sender.sendMessage(this.messages.text("role.syncing", accounts, Math.max(1, accounts / 2)));
                this.sync.syncAll(report -> sender.sendMessage(this.messages.text("role.synced", report.accounts.get(), report.added.get(),
                        report.removed.get(), report.nicknames.get(), report.notFound.get(), report.unknownGroups.get(), report.failed.get())));
            }
            default -> {
                var mapped = this.sync.roles();
                sender.sendMessage(this.messages.text("role.listHead", mapped.size()));
                mapped.forEach((group, role) -> sender.sendMessage(this.messages.text("role.line", group, this.roleLabel(role))));
            }
        }
    }

    private String roleLabel(String role) {
        return this.roleLabel(role, "role.unknownRole");
    }

    private String roleLabel(String role, String unknownKey) {
        String name = this.sync.roleName(role);
        return name == null ? role + this.messages.text(unknownKey) : name + " (" + role + ")";
    }

    private String setRole(String group, String role) {
        if (!role.matches("\\d{15,25}")) {
            return this.messages.text("role.badId");
        }
        this.sync.setRole(group, role);
        this.saveRoles();
        return this.messages.text("role.set", group, this.roleLabel(role));
    }

    private String removeRole(String group) {
        if (!this.sync.roles().containsKey(group)) {
            return this.messages.text("role.none", group);
        }
        this.sync.removeRole(group);
        this.saveRoles();
        return this.messages.text("role.removed", group);
    }

    private void roleWindow(Player admin) { roleWindow(admin, 0); }

    private void roleWindow(Player admin, int page) {
        if (!requireAdmin(admin)) return;
        if (this.sync == null) { statusWindow(admin); return; }
        var mapped = this.sync.roles();
        java.util.List<String> all = mapped.keySet().stream().sorted().toList();
        int pages = Math.max(1, (all.size() + 7) / 8), current = Math.max(0, Math.min(page, pages - 1));
        var window = new cn.nukkit.form.window.FormWindowSimple(this.messages.text("ui.role.title") + " (" + (current + 1) + "/" + pages + ")", this.messages.text("ui.role.hint"));
        java.util.List<Runnable> actions = new java.util.ArrayList<>();
        window.addButton(new cn.nukkit.form.element.ElementButton(this.messages.text("ui.role.back"))); actions.add(() -> statusWindow(admin));
        window.addButton(Ui.button(this.messages.text("ui.role.add"), "textures/ui/color_plus")); actions.add(() -> roleEditWindow(admin, "", ""));
        window.addButton(Ui.button(this.messages.text("ui.role.sync"), "textures/ui/refresh")); actions.add(() -> {
            int accounts = this.sync.accounts(); this.sync.syncAll();
            admin.sendMessage(this.messages.text("role.syncing", accounts, Math.max(1, accounts / 2)));
        });
        for (String group : all.subList(current * 8, Math.min(all.size(), (current + 1) * 8))) {
            window.addButton(new cn.nukkit.form.element.ElementButton(this.messages.text("ui.role.entry", group, this.roleLabel(mapped.get(group), "role.unknownRole_btn"))));
            actions.add(() -> roleEditWindow(admin, group, mapped.get(group)));
        }
        if (current > 0) { window.addButton(Ui.button(this.messages.text("ui.role.previous"), "textures/ui/arrow_left")); actions.add(() -> roleWindow(admin, current - 1)); }
        if (current + 1 < pages) { window.addButton(Ui.button(this.messages.text("ui.role.next"), "textures/ui/arrow_right")); actions.add(() -> roleWindow(admin, current + 1)); }
        this.ui.show(admin, window, answer -> {
            if (!requireAdmin(admin)) return;
            int id = ((cn.nukkit.form.response.FormResponseSimple) answer).getClickedButtonId();
            if (id >= 0 && id < actions.size()) actions.get(id).run();
        });
    }
    private void roleEditWindow(Player admin, String group, String role) {
        if (!requireAdmin(admin)) return;
        boolean adding = group.isEmpty();
        var window = new cn.nukkit.form.window.FormWindowCustom(this.messages.text(adding ? "ui.role.add" : "ui.role.edit"));
        window.addElement(new cn.nukkit.form.element.ElementInput(this.messages.text("ui.role.group"), this.messages.text("ui.role.groupHint"), group));
        window.addElement(new cn.nukkit.form.element.ElementInput(this.messages.text("ui.role.roleId"), "", role));
        if (!adding) {
            window.addElement(new cn.nukkit.form.element.ElementToggle(this.messages.text("ui.role.delete"), false));
        }
        this.ui.show(admin, window, answer -> {
            if (!requireAdmin(admin)) return;
            var response = (cn.nukkit.form.response.FormResponseCustom) answer;
            if (!admin.hasPermission(PERMISSION_ADMIN)) {
                return;
            }
            String newGroup = response.getInputResponse(0).trim().toLowerCase(Locale.ROOT);
            if (!adding && response.getToggleResponse(2)) {
                admin.sendMessage(this.removeRole(group));
            } else if (newGroup.isEmpty()) {
                admin.sendMessage(this.messages.text("role.usage"));
            } else {
                if (!adding && !newGroup.equals(group)) {
                    this.sync.removeRole(group);
                }
                admin.sendMessage(this.setRole(newGroup, response.getInputResponse(1).trim()));
            }
            this.roleWindow(admin);
        });
    }

    private void linkWindow(Player admin) {
        if (!requireAdmin(admin)) return;
        var window = new cn.nukkit.form.window.FormWindowCustom(this.messages.text("ui.status.link"));
        window.addElement(new cn.nukkit.form.element.ElementInput(this.messages.text("ui.status.player"), "", ""));
        window.addElement(new cn.nukkit.form.element.ElementInput(this.messages.text("ui.status.discordId"), "", ""));
        this.ui.show(admin, window, answer -> {
            if (!requireAdmin(admin)) return;
            var response = (cn.nukkit.form.response.FormResponseCustom) answer;
            if (admin.hasPermission(PERMISSION_ADMIN)) {
                this.link(admin, new String[]{"link", response.getInputResponse(0).trim(), response.getInputResponse(1).trim()}, true);
            }
        });
    }

    private void unlinkWindow(Player admin) {
        if (!requireAdmin(admin)) return;
        var window = new cn.nukkit.form.window.FormWindowCustom(this.messages.text("ui.status.unlink"));
        window.addElement(new cn.nukkit.form.element.ElementInput(this.messages.text("ui.status.player"), "", ""));
        this.ui.show(admin, window, answer -> {
            if (!requireAdmin(admin)) return;
            String name = ((cn.nukkit.form.response.FormResponseCustom) answer).getInputResponse(0).trim();
            if (name.isEmpty()) {
                return;
            }
            var confirm = new cn.nukkit.form.window.FormWindowModal(this.messages.text("ui.status.confirmTitle"),
                    this.messages.text("ui.status.confirmBody", name), this.messages.text("ui.status.yes"), this.messages.text("ui.status.no"));
            this.ui.show(admin, confirm, reply -> {
                if (!requireAdmin(admin)) return;
                if (((cn.nukkit.form.response.FormResponseModal) reply).getClickedButtonId() == 0 && admin.hasPermission(PERMISSION_ADMIN)) {
                    this.unlink(admin, new String[]{"unlink", name}, true);
                }
            });
        });
    }

    private void link(CommandSender sender, String[] args, boolean admin) {
        if (args.length == 3) {
            // /discord link <player> <Discord user id>: only for operators
            if (!admin) {
                sender.sendMessage(this.messages.text("err.needOpLink"));
                return;
            }
            UUID target = this.resolve(sender, args[1]);
            if (target == null) {
                return;
            }
            String discordId = args[2].trim();
            if (!discordId.matches("\\d{15,25}")) {
                sender.sendMessage(this.messages.text("err.invalidDiscordId"));
                return;
            }
            LinkService.Result result = this.links.link(target, discordId, this.nameOfPlayer(target));
            sender.sendMessage(this.describe(result, target));
            if (result == LinkService.Result.LINKED) {
                this.getLogger().info(this.messages.text("log.linkedByAdmin", sender.getName(), target, discordId));
                this.sync.sync(target, discordId);
            }
            return;
        }

        if (!(sender instanceof Player)) {
            sender.sendMessage(this.messages.text("msg.link.usageConsole"));
            return;
        }
        Player player = (Player) sender;
        UUID uuid = player.getUniqueId();
        if (args.length == 1) {
            if (this.links.discordUserOf(uuid).isPresent()) {
                sender.sendMessage(this.messages.text("msg.link.alreadyLinked"));
                return;
            }
            String code = this.links.codes().issue(PendingCodes.Side.GAME, uuid.toString());
            int minutes = Math.max(1, this.getConfig().getInt("link.code-ttl-seconds", 600) / 60);
            sender.sendMessage(this.messages.text("msg.link.code", code, minutes));
            sender.sendMessage(this.messages.text("msg.link.codeHint", code));
            if (this.service == null || !this.service.isReady()) {
                sender.sendMessage(this.messages.text("msg.link.botNotReady"));
            }
            return;
        }
        if (args.length == 2) {
            LinkService.Confirmation result = this.links.confirm(PendingCodes.Side.GAME, uuid.toString(), args[1]);
            switch (result.outcome()) {
                case LOCKED:
                    sender.sendMessage(this.messages.text("err.codeLocked", this.links.codes().lockoutSeconds()));
                    return;
                case WRONG_OR_EXPIRED:
                    sender.sendMessage(this.messages.text("err.codeWrong"));
                    return;
                default:
                    sender.sendMessage(this.describe(result.result(), result.match().player()));
                    if (result.result() == LinkService.Result.LINKED) {
                        UUID linked = result.match().player();
                        String linkedName = sender.getName();
                        this.getServer().getScheduler().scheduleTask(this, () -> this.links.updateName(linked, linkedName), true);
                        this.sync.sync(result.match().player(), result.match().discordUser());
                    }
                    return;
            }
        }
        sender.sendMessage(this.messages.text("msg.link.usage"));
    }

    private void unlink(CommandSender sender, String[] args, boolean admin) {
        UUID target;
        if (args.length >= 2) {
            if (!admin) {
                sender.sendMessage(this.messages.text("err.needOpUnlink"));
                return;
            }
            target = this.resolve(sender, args[1]);
            if (target == null) {
                return;
            }
        } else if (sender instanceof Player) {
            target = ((Player) sender).getUniqueId();
        } else {
            sender.sendMessage(this.messages.text("msg.unlink.usageConsole"));
            return;
        }
        if (this.links.unlinkPlayer(target)) {
            sender.sendMessage(this.messages.text("msg.unlink.done"));
            if (args.length >= 2) {
                this.getLogger().info(this.messages.text("log.unlinkedByAdmin", sender.getName(), target));
            }
        } else {
            sender.sendMessage(this.messages.text("err.unlinkNone"));
        }
    }

    private void info(CommandSender sender, String[] args, boolean admin) {
        UUID target;
        if (args.length >= 2) {
            if (!admin) {
                sender.sendMessage(this.messages.text("err.needOpInfo"));
                return;
            }
            target = this.resolve(sender, args[1]);
            if (target == null) {
                return;
            }
        } else if (sender instanceof Player) {
            target = ((Player) sender).getUniqueId();
        } else {
            sender.sendMessage(this.messages.text("msg.info.usageConsole"));
            return;
        }
        String discord = this.links.discordUserOf(target).orElse(null);
        sender.sendMessage(discord == null ? this.messages.text("msg.info.notLinked") : this.messages.text("msg.info.linked", discord));
    }

    /** A player name to the UUID, with the reason when there is none. */
    private UUID resolve(CommandSender sender, String name) {
        Player online = Server.getInstance().getPlayerExact(name);
        if (online != null) {
            return online.getUniqueId();
        }
        IPlayer offline = Server.getInstance().getOfflinePlayer(name);
        if (offline == null || offline.getUniqueId() == null || !offline.hasPlayedBefore()) {
            sender.sendMessage(this.messages.text("err.playerNotFound", name));
            return null;
        }
        return offline.getUniqueId();
    }

    private String nameOfPlayer(UUID player) {
        String name = Server.getInstance().getOfflinePlayer(player).getName();
        return name != null ? name : this.links.lastNameOf(player).orElse(null);
    }

    private String describe(LinkService.Result result, UUID player) {
        String name = this.nameOfPlayer(player);
        switch (result) {
            case LINKED:
                return this.messages.text("msg.link.done", name == null ? player : name);
            case ALREADY_LINKED:
                return this.messages.text("msg.link.already");
            case PLAYER_HAS_OTHER:
                return this.messages.text("err.link.playerHasOther");
            case DISCORD_HAS_OTHER:
                return this.messages.text("err.link.discordHasOther");
            default:
                return this.messages.text("err.link.saveFailed");
        }
    }
    private void closePlan(){if(planControl!=null)planControl.registered(false);if(plan!=null)try{plan.close();}catch(Exception|LinkageError e){getLogger().warning(messages.text("plan.unavailable",e.getClass().getSimpleName()));}finally{plan=null;}}
    private void refreshPlan(){closePlan();
        if(planControl==null)planControl=new dev.toka.discord.plan.PlanControl(this,this::refreshPlan,()->java.util.Set.of("bound"),(key,args)->messages.text(key,args),"discord");var plugin=getServer().getPluginManager().getPlugin("Plan");
        if(links==null||!planControl.shouldRegister()||!planControl.options().has("bound"))return;
        try{var extension=new dev.toka.discord.plan.PlanExtension(links::hasBinding,key->messages.text(key));
            if(extension.register()){plan=extension;planControl.registered(true);getLogger().info(messages.text("plan.ready"));}else getLogger().warning(messages.text("plan.unsupported"));
        }catch(RuntimeException|LinkageError e){getLogger().warning(messages.text("plan.unavailable",e.getClass().getSimpleName()));}}
    @EventHandler public void planEnable(cn.nukkit.event.plugin.PluginEnableEvent e){if("Plan".equals(e.getPlugin().getName()))refreshPlan();}
    @EventHandler public void planDisable(cn.nukkit.event.plugin.PluginDisableEvent e){if("Plan".equals(e.getPlugin().getName()))closePlan();}    public String planStatusJson(){return planControl.statusJson();}
    public boolean configurePlan(String mode,String[] fields){return planControl.configure(mode,fields);}

    /** Commands are registered here, not in plugin.yml, so that their texts come from the language files. */
    private void registerCommand(String name, String permission, String description, String usage, String... aliases) {
        if (getCommand(name) != null) return;
        var command = new cn.nukkit.command.PluginCommand<>(name, this);
        command.setDescription(description);
        command.setUsage(usage);
        if (permission != null) command.setPermission(permission);
        if (aliases.length > 0) command.setAliases(aliases);
        getServer().getCommandMap().register(getDescription().getName(), command);
    }

    /** The client merges enums by name, so the name is made from the values. */
    private static cn.nukkit.command.data.CommandEnum unique(String... values) {
        return new cn.nukkit.command.data.CommandEnum("toka_" + String.join("_", values), values);
    }
}
