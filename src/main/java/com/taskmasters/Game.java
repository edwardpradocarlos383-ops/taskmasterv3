package com.taskmasters;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.world.GameMode;

import java.util.*;

/** Toda a logica da corrida: corpo compartilhado, turnos, tela preta e deteccao de tarefas. */
public final class Game {
    private Game() {}

    /** true = a tarefa de um jogador so conta se ele estiver controlando o corpo naquele momento. */
    static final boolean ONLY_OWN_TURN = true;

    static boolean running = false;
    static final List<UUID> order = new ArrayList<>();
    static final Map<UUID, Task> tasks = new HashMap<>();
    static final Map<UUID, List<ItemStack>> stash = new HashMap<>();
    static final Map<UUID, GameMode> modes = new HashMap<>();
    static final Random RNG = new Random();
    static int current = 0;
    static int turnTicks = 2400;
    static int ticksLeft = 2400;

    // ------------------------------------------------------------ comandos

    static void registerCommands(CommandDispatcher<ServerCommandSource> d) {
        d.register(CommandManager.literal("tm")
            .requires(CommandManager.requirePermissionLevel(CommandManager.GAMEMASTERS_CHECK))
            .then(CommandManager.literal("iniciar")
                .executes(c -> start(c.getSource(), 120))
                .then(CommandManager.argument("segundos", IntegerArgumentType.integer(10, 3600))
                    .executes(c -> start(c.getSource(), IntegerArgumentType.getInteger(c, "segundos")))))
            .then(CommandManager.literal("parar").executes(c -> {
                if (!running) { c.getSource().sendError(Text.literal("Nenhuma corrida em andamento.")); return 0; }
                broadcast(c.getSource().getServer(), "§cCorrida cancelada.");
                stop(c.getSource().getServer());
                return 1;
            }))
            .then(CommandManager.literal("concluir")
                .then(CommandManager.argument("jogador", EntityArgumentType.player()).executes(c -> {
                    if (!running) { c.getSource().sendError(Text.literal("Nenhuma corrida em andamento.")); return 0; }
                    ServerPlayerEntity p = EntityArgumentType.getPlayer(c, "jogador");
                    Task t = tasks.get(p.getUuid());
                    if (t == null) { c.getSource().sendError(Text.literal("Esse jogador nao esta na corrida.")); return 0; }
                    t.markDone();
                    win(c.getSource().getServer(), p.getUuid());
                    return 1;
                }))));

        d.register(CommandManager.literal("tarefa").executes(c -> {
            ServerPlayerEntity p = c.getSource().getPlayer();
            Task t = p == null ? null : tasks.get(p.getUuid());
            if (!running || t == null) { c.getSource().sendError(Text.literal("Voce nao esta em uma corrida.")); return 0; }
            c.getSource().sendFeedback(() -> Text.literal("§6Sua tarefa: §f" + t.description), false);
            return 1;
        }));
    }

    // ------------------------------------------------------------ iniciar / parar

    static int start(ServerCommandSource src, int seconds) {
        if (running) { src.sendError(Text.literal("A corrida ja esta em andamento. Use /tm parar.")); return 0; }
        MinecraftServer s = src.getServer();
        List<ServerPlayerEntity> ps = new ArrayList<>(s.getPlayerManager().getPlayerList());
        if (ps.size() < 2) { src.sendError(Text.literal("Precisa de pelo menos 2 jogadores online.")); return 0; }

        ServerPlayerEntity ref = src.getPlayer() != null ? src.getPlayer() : ps.get(0);
        ServerWorld w = ref.getEntityWorld();
        double x = ref.getX(), y = ref.getY(), z = ref.getZ();
        float yaw = ref.getYaw(), pitch = ref.getPitch();

        Collections.shuffle(ps);
        order.clear(); tasks.clear(); stash.clear(); modes.clear();
        List<Task> picked = Tasks.pick(ps.size());

        for (int i = 0; i < ps.size(); i++) {
            ServerPlayerEntity p = ps.get(i);
            order.add(p.getUuid());
            tasks.put(p.getUuid(), picked.get(i));
            stash.put(p.getUuid(), snapshot(p));   // guarda o inventario original
            modes.put(p.getUuid(), p.getGameMode());
            wipe(p);
            p.clearStatusEffects();
        }

        // o primeiro da fila vira o corpo, comecando onde o dono do mundo esta
        ServerPlayerEntity first = ps.get(0);
        first.changeGameMode(GameMode.SURVIVAL);
        tp(first, w, x, y, z, yaw, pitch);
        first.setHealth(first.getMaxHealth());
        first.getHungerManager().setFoodLevel(20);
        first.getHungerManager().setSaturationLevel(5f);
        first.setExperienceLevel(0);
        first.setExperiencePoints(0);

        for (int i = 1; i < ps.size(); i++) {
            ServerPlayerEntity p = ps.get(i);
            p.changeGameMode(GameMode.SPECTATOR);
            toSky(p, w, x, z);
        }

        current = 0;
        turnTicks = seconds * 20;
        ticksLeft = turnTicks;
        running = true;

        for (ServerPlayerEntity p : ps) {
            p.sendMessage(Text.literal("§6Sua tarefa: §f" + tasks.get(p.getUuid()).description), false);
        }
        broadcast(s, "§aCorrida iniciada! Turnos de " + seconds + "s. Ordem sorteada.");
        pushState(s);
        return 1;
    }

    static void stop(MinecraftServer s) {
        if (!running) return;
        running = false;

        ServerPlayerEntity body = order.isEmpty() ? null : get(s, order.get(current));
        ServerWorld w = body != null ? body.getEntityWorld() : s.getOverworld();
        double x = body != null ? body.getX() : 0, y = body != null ? body.getY() : 100, z = body != null ? body.getZ() : 0;
        float yaw = body != null ? body.getYaw() : 0, pitch = body != null ? body.getPitch() : 0;

        // itens do corpo caem no chao
        if (body != null) {
            PlayerInventory inv = body.getInventory();
            for (int i = 0; i < inv.size(); i++) {
                ItemStack st = inv.getStack(i);
                if (!st.isEmpty()) body.dropItem(st.copy(), true, false);
            }
            wipe(body);
        }

        for (UUID id : order) {
            ServerPlayerEntity p = get(s, id);
            if (p == null) continue;
            p.changeGameMode(modes.getOrDefault(id, GameMode.SURVIVAL));
            if (p != body) tp(p, w, x, y, z, yaw, pitch);
            load(p, stash.get(id));
            p.setHealth(p.getMaxHealth());
            send(p, new StatePayload(false, "", ""));
        }
        order.clear(); tasks.clear(); stash.clear(); modes.clear();
    }

    static void win(MinecraftServer s, UUID owner) {
        ServerPlayerEntity w = get(s, owner);
        Task t = tasks.get(owner);
        String name = w != null ? w.getName().getString() : "Alguem";
        broadcast(s, "§a§l" + name + " VENCEU! §r§7Tarefa: §f" + (t != null ? t.description : ""));
        stop(s);
    }

    // ------------------------------------------------------------ tick

    static void tick(MinecraftServer s) {
        if (!running) return;
        ServerPlayerEntity cur = get(s, order.get(current));
        if (cur == null) { advance(s); return; }
        if (cur.isDead()) return; // pausa o relogio enquanto o corpo esta morto

        ticksLeft--;
        if (s.getTicks() % 10 == 0) {
            check(s, cur);
            if (!running) return;
        }
        if (s.getTicks() % 20 == 0) pushState(s);
        if (ticksLeft <= 0) advance(s);
    }

    static void advance(MinecraftServer s) {
        int n = order.size();
        for (int i = 1; i <= n; i++) {
            int idx = (current + i) % n;
            if (get(s, order.get(idx)) != null) { switchTo(s, idx); return; }
        }
        broadcast(s, "§cNinguem online. Corrida encerrada.");
        stop(s);
    }

    static void switchTo(MinecraftServer s, int idx) {
        ServerPlayerEntity from = get(s, order.get(current));
        ServerPlayerEntity to = get(s, order.get(idx));
        if (to == null) return;
        if (from != null && from != to) {
            to.changeGameMode(GameMode.SURVIVAL);
            copyBody(from, to);
            ServerWorld w = to.getEntityWorld();
            from.changeGameMode(GameMode.SPECTATOR);
            toSky(from, w, to.getX(), to.getZ());
            // quem ja esta esperando em outra dimensao vai para o ceu da dimensao atual do corpo
            for (UUID id : order) {
                ServerPlayerEntity p = get(s, id);
                if (p != null && p != to && p.getEntityWorld() != w) toSky(p, w, to.getX(), to.getZ());
            }
        }
        current = idx;
        ticksLeft = turnTicks;
        to.sendMessage(Text.literal("§6Sua vez! Tarefa: §f" + tasks.get(to.getUuid()).description), false);
        pushState(s);
    }

    // ------------------------------------------------------------ corpo compartilhado

    static void copyBody(ServerPlayerEntity f, ServerPlayerEntity t) {
        ServerWorld w = f.getEntityWorld();

        // inventario + armadura + mao secundaria (copia slot a slot)
        PlayerInventory fi = f.getInventory();
        PlayerInventory ti = t.getInventory();
        int n = Math.min(fi.size(), ti.size());
        for (int i = 0; i < n; i++) ti.setStack(i, fi.getStack(i).copy());
        wipe(f);

        t.clearStatusEffects();
        for (StatusEffectInstance e : List.copyOf(f.getStatusEffects())) {
            t.addStatusEffect(new StatusEffectInstance(e));
        }
        f.clearStatusEffects();

        tp(t, w, f.getX(), f.getY(), f.getZ(), f.getYaw(), f.getPitch());

        t.setHealth(f.getHealth());
        t.getHungerManager().setFoodLevel(f.getHungerManager().getFoodLevel());
        t.getHungerManager().setSaturationLevel(f.getHungerManager().getSaturationLevel());

        t.experienceLevel = f.experienceLevel;
        t.experienceProgress = f.experienceProgress;
        t.totalExperience = f.totalExperience;

        t.setFireTicks(f.getFireTicks());
        t.fallDistance = f.fallDistance;
    }

    /** Coloca o jogador no ponto mais alto possivel, num lugar aleatorio ao redor do corpo. */
    static void toSky(ServerPlayerEntity p, ServerWorld w, double cx, double cz) {
        double x = cx + (RNG.nextDouble() - 0.5) * 600;
        double z = cz + (RNG.nextDouble() - 0.5) * 600;
        tp(p, w, x, w.getTopY(), z, 0f, 90f);
    }

    static void tp(ServerPlayerEntity p, ServerWorld w, double x, double y, double z, float yaw, float pitch) {
        p.teleport(w, x, y, z, Set.of(), yaw, pitch, false);
    }

    // ------------------------------------------------------------ inventario

    static List<ItemStack> snapshot(ServerPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        List<ItemStack> l = new ArrayList<>();
        for (int i = 0; i < inv.size(); i++) l.add(inv.getStack(i).copy());
        return l;
    }

    static void wipe(ServerPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) inv.setStack(i, ItemStack.EMPTY);
    }

    static void load(ServerPlayerEntity p, List<ItemStack> l) {
        wipe(p);
        if (l == null) return;
        PlayerInventory inv = p.getInventory();
        int n = Math.min(inv.size(), l.size());
        for (int i = 0; i < n; i++) inv.setStack(i, l.get(i).copy());
    }

    // ------------------------------------------------------------ tarefas

    static void onDeath(LivingEntity victim, DamageSource src) {
        if (!running) return;
        if (!(src.getAttacker() instanceof ServerPlayerEntity p)) return;
        if (!p.getUuid().equals(order.get(current))) return;
        for (Map.Entry<UUID, Task> e : tasks.entrySet()) {
            if (ONLY_OWN_TURN && !e.getKey().equals(p.getUuid())) continue;
            e.getValue().onKill(p, victim, src);
        }
        check(p.getEntityWorld().getServer(), p);
    }

    static void check(MinecraftServer s, ServerPlayerEntity cur) {
        for (Map.Entry<UUID, Task> e : new ArrayList<>(tasks.entrySet())) {
            if (ONLY_OWN_TURN && !e.getKey().equals(cur.getUuid())) continue;
            Task t = e.getValue();
            if (!t.isManual()) t.poll(cur);
            if (t.isDone()) { win(s, e.getKey()); return; }
        }
    }

    // ------------------------------------------------------------ HUD / tela preta

    static void pushState(MinecraftServer s) {
        int n = order.size();
        int secs = (ticksLeft + 19) / 20;
        for (int i = 0; i < n; i++) {
            ServerPlayerEntity p = get(s, order.get(i));
            if (p == null) continue;
            if (i == current) {
                Task t = tasks.get(order.get(i));
                String pr = t.progress();
                p.sendMessage(Text.literal("§6Tarefa: §f" + t.description
                        + (pr.isEmpty() ? "" : " §e(" + pr + ")") + " §7| §c" + secs + "s"), true);
                send(p, new StatePayload(false, "", ""));
            } else {
                int d = ((i - current) % n + n) % n; // quantos turnos faltam (1 = proximo)
                String l1, l2 = "";
                if (d == 1) {
                    l1 = "Faltam " + secs + " segundos para voce jogar";
                } else {
                    ServerPlayerEntity ahead = get(s, order.get((i - 1 + n) % n));
                    String name = ahead != null ? ahead.getName().getString() : "Alguem";
                    l1 = name + " esta na sua frente";
                    l2 = "Sua vez em ~" + (secs + (d - 1) * (turnTicks / 20)) + "s";
                }
                send(p, new StatePayload(true, l1, l2));
            }
        }
    }

    // ------------------------------------------------------------ utilitarios

    static ServerPlayerEntity get(MinecraftServer s, UUID id) {
        return s.getPlayerManager().getPlayer(id);
    }

    static void send(ServerPlayerEntity p, StatePayload payload) {
        if (ServerPlayNetworking.canSend(p, StatePayload.ID)) ServerPlayNetworking.send(p, payload);
    }

    static void broadcast(MinecraftServer s, String msg) {
        s.getPlayerManager().broadcast(Text.literal(msg), false);
    }
}
