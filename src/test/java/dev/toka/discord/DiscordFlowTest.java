package dev.toka.discord;

import cn.nukkit.Player;
import dev.toka.discord.link.MemberSync;
import cn.nukkit.event.player.PlayerFormRespondedEvent;
import cn.nukkit.form.window.FormWindow;
import cn.nukkit.form.window.FormWindowSimple;
import dev.toka.i18n.Messages;
import org.junit.Test;
import java.nio.file.Files;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class DiscordFlowTest {
    private void set(Main plugin, String name, Object value) throws Exception { var field = Main.class.getDeclaredField(name); field.setAccessible(true); field.set(plugin, value); }
    private Main plugin(Ui ui) throws Exception {
        Main plugin = mock(Main.class, CALLS_REAL_METHODS);
        set(plugin, "messages", new Messages(getClass().getClassLoader(), Files.createTempDirectory("discord-flow"), "zh-TW", ignored -> {})); set(plugin, "ui", ui); return plugin;
    }

    @Test public void anAdminWithoutUsePermissionCanViewDisabledStatusWithoutDeadButtons() throws Exception {
        Ui ui = new Ui(); Main plugin = plugin(ui); Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID()); when(player.hasPermission(Main.PERMISSION_ADMIN)).thenReturn(true);
        List<FormWindow> forms = new ArrayList<>(); when(player.showFormWindow(any())).thenAnswer(call -> { forms.add(call.getArgument(0)); return forms.size(); });
        plugin.onCommand(player, null, "discord", new String[]{"status"});
        assertEquals(1, ((FormWindowSimple) forms.getLast()).getButtons().size());
    }

    @Test public void rolePagesStaySmallAndRevokedPermissionStopsNavigation() throws Exception {
        Ui ui = new Ui(); Main plugin = plugin(ui); Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID()); when(player.hasPermission(Main.PERMISSION_ADMIN)).thenReturn(true);
        MemberSync sync = mock(MemberSync.class); var roles = new LinkedHashMap<String, String>();
        for (int i = 0; i < 25; i++) roles.put(String.format("group%02d", i), "12345678901234567");
        when(sync.roles()).thenReturn(roles); set(plugin, "sync", sync);
        List<FormWindow> forms = new ArrayList<>(); when(player.showFormWindow(any())).thenAnswer(call -> { forms.add(call.getArgument(0)); return forms.size(); });
        var open = Main.class.getDeclaredMethod("roleWindow", Player.class); open.setAccessible(true); open.invoke(plugin, player);
        for (int page = 0; page < 3; page++) {
            var form = (FormWindowSimple) forms.getLast(); assertTrue(form.getButtons().size() <= 13);
            int id = forms.size(); form.setResponse(String.valueOf(form.getButtons().size() - 1)); ui.responded(new PlayerFormRespondedEvent(player, id, form));
        }
        assertTrue(((FormWindowSimple) forms.getLast()).getTitle().contains("4/4"));
        when(player.hasPermission(Main.PERMISSION_ADMIN)).thenReturn(false);
        var form = (FormWindowSimple) forms.getLast(); int count = forms.size();
        form.setResponse(String.valueOf(form.getButtons().size() - 1)); ui.responded(new PlayerFormRespondedEvent(player, count, form));
        assertEquals(count, forms.size()); verify(sync, never()).syncAll();
    }
}
