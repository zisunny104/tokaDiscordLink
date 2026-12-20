package dev.toka.discord;

import cn.nukkit.Player;
import cn.nukkit.event.player.PlayerFormRespondedEvent;
import cn.nukkit.form.window.*;
import dev.toka.discord.link.LinkService;
import dev.toka.i18n.Messages;
import org.junit.Test;
import java.nio.file.Files;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class PlayerNavigationTest {
    private void set(Main plugin, String name, Object value) throws Exception { var f = Main.class.getDeclaredField(name); f.setAccessible(true); f.set(plugin, value); }
    @Test public void aPlayerCanReachLinkingWithoutAdminAndRevokedAccessBlocksItsCallback() throws Exception {
        Ui ui = new Ui(); Main plugin = mock(Main.class, CALLS_REAL_METHODS); Player player = mock(Player.class);
        set(plugin, "messages", new Messages(getClass().getClassLoader(), Files.createTempDirectory("discord-player"), "zh-TW", ignored -> {})); set(plugin, "ui", ui);
        LinkService links = mock(LinkService.class); set(plugin, "links", links);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID()); when(player.hasPermission(Main.PERMISSION_USE)).thenReturn(true);
        when(links.discordUserOf(any())).thenReturn(Optional.empty());
        List<FormWindow> forms = new ArrayList<>(); when(player.showFormWindow(any())).thenAnswer(c -> { forms.add(c.getArgument(0)); return forms.size(); });
        plugin.onCommand(player, null, "discord", new String[0]); assertTrue(forms.isEmpty());
        plugin.onCommand(player, null, "discord", new String[]{"menu"});
        var menu = (FormWindowSimple) forms.getLast(); assertEquals(4, menu.getButtons().size());
        menu.setResponse("1"); ui.responded(new PlayerFormRespondedEvent(player, 1, menu));
        assertTrue(forms.getLast() instanceof FormWindowCustom);
        when(player.hasPermission(Main.PERMISSION_USE)).thenReturn(false);
        forms.getLast().setResponse("[\"123456\"]"); ui.responded(new PlayerFormRespondedEvent(player, 2, forms.getLast()));
        verify(links, never()).confirm(any(), anyString(), anyString());
    }

    @Test public void unavailableBindingHasNoLinkButtons() throws Exception {
        Ui ui = new Ui(); Main plugin = mock(Main.class, CALLS_REAL_METHODS); Player player = mock(Player.class);
        set(plugin, "messages", new Messages(getClass().getClassLoader(), Files.createTempDirectory("discord-disabled"), "zh-TW", ignored -> {})); set(plugin, "ui", ui);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID()); when(player.hasPermission(Main.PERMISSION_USE)).thenReturn(true);
        var captor = org.mockito.ArgumentCaptor.forClass(FormWindow.class);
        plugin.onCommand(player, null, "discord", new String[]{"menu"}); verify(player).showFormWindow(captor.capture());
        assertEquals(2, ((FormWindowSimple) captor.getValue()).getButtons().size());
    }
}