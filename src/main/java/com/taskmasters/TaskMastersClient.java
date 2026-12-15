package com.taskmasters;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.util.Identifier;

public class TaskMastersClient implements ClientModInitializer {
    private static volatile boolean black = false;
    private static volatile String line1 = "";
    private static volatile String line2 = "";

    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(StatePayload.ID, (payload, context) -> {
            black = payload.black();
            line1 = payload.line1();
            line2 = payload.line2();
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> black = false);

        // Elemento desenhado por ULTIMO, por cima de todo o HUD (hotbar, vida, chat...)
        HudElementRegistry.addLast(Identifier.of("taskmasters", "blackout"), (ctx, tickCounter) -> {
            if (!black) return;
            MinecraftClient mc = MinecraftClient.getInstance();
            int w = ctx.getScaledWindowWidth();
            int h = ctx.getScaledWindowHeight();
            ctx.fill(0, 0, w, h, 0xFF000000);
            TextRenderer tr = mc.textRenderer;
            String a = line1;
            String b = line2;
            ctx.drawTextWithShadow(tr, a, (w - tr.getWidth(a)) / 2, h / 2 - 10, 0xFFFFFFFF);
            if (!b.isEmpty()) {
                ctx.drawTextWithShadow(tr, b, (w - tr.getWidth(b)) / 2, h / 2 + 6, 0xFFAAAAAA);
            }
        });
    }
}
