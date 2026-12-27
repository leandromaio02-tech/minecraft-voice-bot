package dev.buddybot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.goal.LookAtPlayerGoal;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import net.minecraft.world.entity.ai.goal.OpenDoorGoal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/** The bot's body. */
public class BuddyEntity extends PathfinderMob {
    public enum Task { FOLLOW, STAY, GOTO, MINE, ATTACK, GIVE, COLLECT }

    public final SimpleContainer inventory = new SimpleContainer(36);
    private UUID ownerId;
    private Task task = Task.FOLLOW;
    private boolean guard = true;

    private Predicate<BlockState> mineFilter;
    private String mineName = "";
    private int mineLeft;
    private BlockPos mineTarget;
    private float mineProgress;
    private int mineStuck;
    private final Set<BlockPos> unreachable = new HashSet<>();

    private BlockPos destination;
    private Predicate<LivingEntity> attackFilter;
    private int attackLeft;
    private String giveItem = "";
    private int giveCount;
    private int taskTicks;

    public BuddyEntity(EntityType<? extends PathfinderMob> type, Level level) {
        super(type, level);
        setPersistenceRequired();
    }

    public static AttributeSupplier.Builder attributes() {
        return createMobAttributes()
                .add(Attributes.MAX_HEALTH, 40)
                .add(Attributes.MOVEMENT_SPEED, 0.32)
                .add(Attributes.ATTACK_DAMAGE, 3)
                .add(Attributes.FOLLOW_RANGE, 48);
    }

    @Override
    protected void registerGoals() {
        goalSelector.addGoal(0, new FloatGoal(this));
        goalSelector.addGoal(1, new OpenDoorGoal(this, true));
        goalSelector.addGoal(2, new MeleeAttackGoal(this, 1.2, true));
        goalSelector.addGoal(8, new LookAtPlayerGoal(this, Player.class, 8));
    }

    @Override
    public boolean removeWhenFarAway(double distance) {
        return false;
    }

    public UUID ownerId() {
        return ownerId;
    }

    public void setOwner(UUID id) {
        ownerId = id;
    }

    private ServerPlayer ownerPlayer(ServerLevel level) {
        return ownerId == null ? null : level.getServer().getPlayerList().getPlayer(ownerId);
    }

    // ---- orders ----

    public void order(Task next) {
        task = next;
        taskTicks = 0;
        setTarget(null);
        getNavigation().stop();
        clearBreaking();
    }

    public void mine(Predicate<BlockState> filter, String name, int count) {
        order(Task.MINE);
        mineFilter = filter;
        mineName = name;
        mineLeft = count;
        unreachable.clear();
    }

    public void goTo(BlockPos pos) {
        order(Task.GOTO);
        destination = pos;
    }

    public void attack(Predicate<LivingEntity> filter, int count) {
        order(Task.ATTACK);
        attackFilter = filter;
        attackLeft = count;
    }

    public void give(String item, int count) {
        order(Task.GIVE);
        giveItem = item;
        giveCount = count;
    }

    public void setGuard(boolean on) {
        guard = on;
        if (!on) setTarget(null);
    }

    public String describeTask() {
        return task + (task == Task.MINE ? " " + mineName + " (" + mineLeft + " left)" : "") + (guard ? ", guarding" : "");
    }

    private void done(String report) {
        order(Task.FOLLOW);
        Brain.event(report);
    }

    // ---- per tick ----

    @Override
    protected void customServerAiStep(ServerLevel level) {
        super.customServerAiStep(level);
        Brain.attach(this);
        taskTicks++;
        if (tickCount % 100 == 0 && getHealth() < getMaxHealth()) heal(2);

        ServerPlayer owner = ownerPlayer(level);
        if (owner == null) return;
        if (owner.level() != level) {
            if (task != Task.STAY) teleportTo(owner.level(), owner.getX(), owner.getY(), owner.getZ(), Set.of(), getYRot(), getXRot(), false);
            return;
        }

        if (tickCount % 10 == 0 && task != Task.ATTACK) defend(level, owner);
        if (getTarget() != null) {
            if (!getTarget().isAlive() || distanceTo(getTarget()) > 32) {
                if (task == Task.ATTACK && !getTarget().isAlive() && --attackLeft <= 0) {
                    done("You finished the fight.");
                }
                setTarget(null);
            }
            clearBreaking();
            return;
        }

        switch (task) {
            case FOLLOW -> follow(owner, 3);
            case STAY -> { }
            case GOTO -> tickGoTo();
            case MINE -> tickMine(level);
            case ATTACK -> tickAttack(level);
            case GIVE -> tickGive(level, owner);
            case COLLECT -> tickCollect(level);
        }
    }

    private void follow(ServerPlayer owner, double stopAt) {
        double distance = distanceTo(owner);
        if (distance > 24) {
            teleportTo(owner.getX(), owner.getY(), owner.getZ());
            getNavigation().stop();
        } else if (distance > stopAt) {
            if (tickCount % 10 == 0) getNavigation().moveTo(owner, 1.15);
        } else {
            getNavigation().stop();
        }
    }

    private void defend(ServerLevel level, ServerPlayer owner) {
        if (!guard || getTarget() != null) return;
        // Creepers are skipped: meleeing them next to the player ends badly.
        List<LivingEntity> foes = level.getEntitiesOfClass(LivingEntity.class, owner.getBoundingBox().inflate(8),
                e -> e instanceof Enemy && !(e instanceof Creeper) && e.isAlive() && hasLineOfSight(e));
        foes.stream().min((a, b) -> Double.compare(distanceToSqr(a), distanceToSqr(b))).ifPresent(this::engage);
    }

    private void engage(LivingEntity foe) {
        equipWeapon();
        setTarget(foe);
    }

    private void tickGoTo() {
        if (distanceToSqr(Vec3.atBottomCenterOf(destination)) < 4) {
            order(Task.STAY);
            Brain.event("You arrived and are waiting there.");
        } else if (tickCount % 20 == 0) {
            getNavigation().moveTo(destination.getX(), destination.getY(), destination.getZ(), 1.15);
            if (taskTicks > 1200) done("You could not reach that spot.");
        }
    }

    private void tickAttack(ServerLevel level) {
        if (tickCount % 10 != 0) return;
        level.getEntitiesOfClass(LivingEntity.class, getBoundingBox().inflate(24),
                        e -> e != this && e.isAlive() && !e.getUUID().equals(ownerId) && attackFilter.test(e))
                .stream().min((a, b) -> Double.compare(distanceToSqr(a), distanceToSqr(b)))
                .ifPresentOrElse(this::engage, () -> done("There is nothing left to attack nearby."));
    }

    // ---- mining ----

    private void clearBreaking() {
        if (mineTarget != null && level() instanceof ServerLevel level) level.destroyBlockProgress(getId(), mineTarget, -1);
        mineTarget = null;
        mineProgress = 0;
        mineStuck = 0;
    }

    private BlockPos findBlock(ServerLevel level) {
        BlockPos origin = blockPosition();
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(origin.offset(-24, -10, -24), origin.offset(24, 12, 24))) {
            double d = pos.distSqr(origin);
            if (d < bestDistance && mineFilter.test(level.getBlockState(pos)) && !unreachable.contains(pos)) {
                best = pos.immutable();
                bestDistance = d;
            }
        }
        return best;
    }

    private void tickMine(ServerLevel level) {
        pickUp(level, 2.5);
        if (mineTarget == null || !mineFilter.test(level.getBlockState(mineTarget))) {
            clearBreaking();
            if (tickCount % 10 != 0) return;
            if (mineLeft <= 0) {
                done("You finished mining " + mineName + ".");
                return;
            }
            mineTarget = findBlock(level);
            if (mineTarget == null) done("No reachable " + mineName + " nearby. " + mineLeft + " still needed.");
            return;
        }

        BlockState state = level.getBlockState(mineTarget);
        Vec3 center = Vec3.atCenterOf(mineTarget);
        if (getEyePosition().distanceToSqr(center) > 25) {
            if (tickCount % 10 == 0) getNavigation().moveTo(center.x, center.y, center.z, 1.1);
            if (++mineStuck > 160) {
                unreachable.add(mineTarget);
                clearBreaking();
            }
            return;
        }

        getNavigation().stop();
        getLookControl().setLookAt(center.x, center.y, center.z);
        equipTool(state);
        ItemStack tool = getMainHandItem();
        boolean correct = !state.requiresCorrectToolForDrops() || tool.isCorrectToolForDrops(state);
        float hardness = state.getDestroySpeed(level, mineTarget);
        if (!correct) {
            done("You need a better tool to mine " + mineName + ".");
            return;
        }
        if (hardness < 0) {
            done("That block cannot be broken.");
            return;
        }
        float speed = Math.max(1, tool.getDestroySpeed(state));
        mineProgress += hardness == 0 ? 1 : speed / hardness / 30f;
        if (taskTicks % 6 == 0) swing(InteractionHand.MAIN_HAND);
        level.destroyBlockProgress(getId(), mineTarget, (int) (mineProgress * 10));
        if (mineProgress >= 1) {
            level.destroyBlock(mineTarget, true, this, 512);
            if (!tool.isEmpty() && hardness > 0) tool.hurtAndBreak(1, this, EquipmentSlot.MAINHAND);
            mineLeft--;
            clearBreaking();
        }
    }

    // ---- items ----

    public static String itemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
    }

    public static String blockId(Block block) {
        return BuiltInRegistries.BLOCK.getKey(block).getPath();
    }

    /** Puts the inventory slot in the main hand and the old hand item back in that slot. */
    public void hold(int slot) {
        ItemStack next = inventory.removeItemNoUpdate(slot);
        ItemStack previous = getMainHandItem().copy();
        setItemSlot(EquipmentSlot.MAINHAND, next);
        inventory.setItem(slot, previous);
    }

    private void equipTool(BlockState state) {
        int best = -1;
        float bestScore = score(getMainHandItem(), state);
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            float s = score(inventory.getItem(i), state);
            if (s > bestScore) {
                best = i;
                bestScore = s;
            }
        }
        if (best >= 0) hold(best);
    }

    private static float score(ItemStack stack, BlockState state) {
        return stack.getDestroySpeed(state) + (stack.isCorrectToolForDrops(state) ? 1000 : 0);
    }

    private void equipWeapon() {
        int best = -1;
        int bestRank = weaponRank(getMainHandItem());
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            int rank = weaponRank(inventory.getItem(i));
            if (rank > bestRank) {
                best = i;
                bestRank = rank;
            }
        }
        if (best >= 0) hold(best);
    }

    private static int weaponRank(ItemStack stack) {
        if (stack.isEmpty()) return 0;
        String id = itemId(stack);
        int kind = id.endsWith("_sword") ? 20 : id.endsWith("_axe") ? 10 : 0;
        if (kind == 0) return 0;
        List<String> materials = List.of("wooden", "golden", "stone", "copper", "iron", "diamond", "netherite");
        return kind + materials.indexOf(id.substring(0, id.indexOf('_'))) + 1;
    }

    public void pickUp(ServerLevel level, double radius) {
        if (tickCount % 5 != 0) return;
        for (ItemEntity drop : level.getEntitiesOfClass(ItemEntity.class, getBoundingBox().inflate(radius), Entity::isAlive)) {
            ItemStack rest = inventory.addItem(drop.getItem().copy());
            if (rest.isEmpty()) drop.discard();
            else drop.setItem(rest);
        }
    }

    private void tickCollect(ServerLevel level) {
        pickUp(level, 2);
        if (tickCount % 10 != 0) return;
        level.getEntitiesOfClass(ItemEntity.class, getBoundingBox().inflate(16),
                        e -> e.isAlive() && inventory.canAddItem(e.getItem()))
                .stream().min((a, b) -> Double.compare(distanceToSqr(a), distanceToSqr(b)))
                .ifPresentOrElse(e -> getNavigation().moveTo(e, 1.15), () -> done("You collected the nearby items."));
        if (taskTicks > 600) done("You stopped collecting items.");
    }

    private void tickGive(ServerLevel level, ServerPlayer owner) {
        follow(owner, 2.5);
        if (distanceTo(owner) > 3) return;
        int left = giveCount;
        for (int i = -1; i < inventory.getContainerSize() && left > 0; i++) {
            ItemStack stack = i < 0 ? getMainHandItem() : inventory.getItem(i);
            if (stack.isEmpty() || !(giveItem.equals("all") || itemId(stack).equals(giveItem))) continue;
            ItemStack handed = stack.split(Math.min(left, stack.getCount()));
            left -= handed.getCount();
            spawnAtLocation(level, handed);
        }
        done(left < giveCount ? "You dropped the items for the player." : "You had none of that to give.");
    }

    public void dropEverything() {
        if (!(level() instanceof ServerLevel level)) return;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.removeItemNoUpdate(i);
            if (!stack.isEmpty()) spawnAtLocation(level, stack);
        }
        ItemStack hand = getMainHandItem().copy();
        setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
        if (!hand.isEmpty()) spawnAtLocation(level, hand);
    }

    // ---- damage and saving ----

    @Override
    public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
        boolean hurt = super.hurtServer(level, source, amount);
        if (hurt && source.getEntity() instanceof Player) {
            Brain.minorEvent("The player just hit you.");
        }
        return hurt;
    }

    @Override
    public void die(DamageSource source) {
        dropEverything();
        Brain.event("You died and dropped your items. The player can bring you back with /buddy spawn.");
        super.die(source);
    }

    @Override
    protected void addAdditionalSaveData(ValueOutput output) {
        super.addAdditionalSaveData(output);
        output.putString("buddy_owner", ownerId == null ? "" : ownerId.toString());
        inventory.storeAsItemList(output.list("buddy_inventory", ItemStack.CODEC));
    }

    @Override
    protected void readAdditionalSaveData(ValueInput input) {
        super.readAdditionalSaveData(input);
        String owner = input.getStringOr("buddy_owner", "");
        ownerId = owner.isEmpty() ? null : UUID.fromString(owner);
        inventory.fromItemList(input.listOrEmpty("buddy_inventory", ItemStack.CODEC));
    }
}
