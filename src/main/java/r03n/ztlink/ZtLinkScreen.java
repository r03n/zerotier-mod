package r03n.ztlink;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LayoutSettings;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/** ZTLink's settings, opened with "Config" in the Mods list. */
public final class ZtLinkScreen extends Screen {
    private static final int WIDTH = 310;

    private final Screen parent;
    private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);
    private Button firewallButton;
    private MultiLineTextWidget firewallText;
    private WindowsFirewall.Status firewall;

    public ZtLinkScreen(Screen parent) {
        super(Component.literal("ZTLink"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        layout.addTitleHeader(title, font);
        LinearLayout contents = layout.addToContents(LinearLayout.vertical().spacing(8));
        contents.defaultCellSetting().alignHorizontallyCenter();
        firewallButton = contents.addChild(Button.builder(Component.empty(), b -> toggleFirewall())
                .width(WIDTH)
                .tooltip(Tooltip.create(Component.literal(
                        "Lets ZeroTier reach the game directly instead of through slower relays. "
                                + "Windows will ask for administrator permission.")))
                .build());
        firewallText = contents.addChild(new MultiLineTextWidget(Component.empty(), font)
                .setMaxWidth(WIDTH).setCentered(true), LayoutSettings::alignHorizontallyCenter);
        layout.addToFooter(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).width(200).build());
        layout.visitWidgets(this::addRenderableWidget);

        CompletableFuture<WindowsFirewall.Outcome> pending = WindowsFirewall.pending();
        if (pending != null) {
            await(pending);
        } else {
            showFirewall(null);
        }
    }

    @Override
    protected void repositionElements() {
        layout.arrangeElements();
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    private void toggleFirewall() {
        await(WindowsFirewall.request(firewall != WindowsFirewall.Status.ON));
    }

    private void await(CompletableFuture<WindowsFirewall.Outcome> request) {
        firewallButton.active = false;
        firewallButton.setMessage(Component.literal("Waiting for Windows..."));
        setFirewallText("Answer the Windows permission prompt. It may be behind the game window.");
        request.thenAcceptAsync(this::showFirewall, minecraft);
    }

    /** @param outcome of the change just requested, or null when only showing the current state */
    private void showFirewall(WindowsFirewall.Outcome outcome) {
        firewall = WindowsFirewall.status();
        String program = WindowsFirewall.program();
        String exe = program == null ? "javaw.exe" : Path.of(program).getFileName().toString();

        firewallButton.active = firewall != WindowsFirewall.Status.UNSUPPORTED;
        firewallButton.setMessage(CommonComponents.optionStatus(
                Component.literal("Allow " + exe + " through Windows Firewall"),
                firewall == WindowsFirewall.Status.ON));

        String state = switch (firewall) {
            case UNSUPPORTED -> "Only needed on Windows.";
            case UNKNOWN -> "Could not read the current Windows Firewall rules.";
            case OFF -> "No ZTLink rule for " + exe + " yet.";
            case ON -> "ZeroTier traffic to " + exe + " is allowed.";
            case BLOCKED -> "Windows Firewall is blocking " + exe + ". Click to unblock it.";
        };
        String prefix = outcome == WindowsFirewall.Outcome.DECLINED ? "Permission was not given. "
                : outcome == WindowsFirewall.Outcome.FAILED ? "The change failed. "
                : "";
        setFirewallText(prefix + state);
    }

    private void setFirewallText(String text) {
        firewallText.setMessage(Component.literal(text));
        repositionElements();
    }
}
