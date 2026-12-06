package io.github.smokahs.culinarycompat.compat.ae2;

import java.util.HashMap;
import java.util.List;

import javax.annotation.Nullable;

import net.blay09.mods.cookingforblockheads.api.IngredientPredicateWithCache;
import net.blay09.mods.cookingforblockheads.api.SourceItem;
import net.blay09.mods.cookingforblockheads.api.capability.IKitchenItemProvider;
import net.blay09.mods.cookingforblockheads.api.capability.IngredientPredicate;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraftforge.registries.ForgeRegistries;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.MEStorage;
import appeng.me.helpers.MachineSource;

// cfb side stuff
public class ItemProvider implements IKitchenItemProvider {

	private final StationBlockEntity blockEntity;
	private final HashMap<String, Integer> usedStackSizes;

	// Culinary Compat fix: the network's available-stacks view, rebuilt at most once per game tick.
	// CFB calls findSource() once per ingredient candidate of every food recipe during a cooking-table
	// scan, and MEStorage.getAvailableStacks() allocates a KeyCounter and walks every mounted inventory
	// on each call - that is the GUI open spike. Read-only: mutating the network still goes through
	// storage.extract()/insert() below.
	private KeyCounter snapshot;
	private long snapshotTick = Long.MIN_VALUE;
	private MEStorage snapshotStorage;
	private Level snapshotLevel;

	public ItemProvider(StationBlockEntity blockEntity) {
		this.blockEntity = blockEntity;
		this.usedStackSizes = new HashMap<>();
	}

	public MEStorage getNetworkStorage() {
		if (!blockEntity.getMode().allowsAEToCFB()) {
			return null;
		}
		return this.blockEntity.getNetworkStorage();
	}

	/**
	 * Available stacks of the linked network for this tick, or {@code null} when there is no usable link.
	 * Rebuilt only when the tick, the level or the backing storage changes, so a full cooking-table scan
	 * costs one copy of the network instead of one per ingredient candidate.
	 */
	@Nullable
	private KeyCounter snapshot() {
		MEStorage storage = getNetworkStorage();
		Level level = blockEntity.getLevel();
		if (storage == null || level == null) {
			invalidateSnapshot();
			return null;
		}
		long now = level.getGameTime();
		if (snapshot == null || snapshotTick != now || snapshotStorage != storage || snapshotLevel != level) {
			snapshot = storage.getAvailableStacks();
			snapshotTick = now;
			snapshotStorage = storage;
			snapshotLevel = level;
		}
		return snapshot;
	}

	private void invalidateSnapshot() {
		snapshot = null;
		snapshotStorage = null;
		snapshotLevel = null;
	}

	@Override
	public void resetSimulation() {
		usedStackSizes.replaceAll((n, v) -> 0);
	}

	@Override
	public int getSimulatedUseCount(int slot) {
		return 0;
	}

	public int getSimulatedUseCount(String key) {
		return usedStackSizes.getOrDefault(key, 0);
	}

	@Override
	public ItemStack useItemStack(int slot, int amount, boolean simulate, List<IKitchenItemProvider> inventories,
			boolean requireBucket) {
		return ItemStack.EMPTY;
	}

	public void useItemStack(ItemStack itemStack, int amount, boolean simulate, List<IKitchenItemProvider> inventories,
			boolean requireBucket) {
		MEStorage storage = getNetworkStorage();
		if (storage == null) {
			return;
		}
		String itemRegistryName = ForgeRegistries.ITEMS.getKey(itemStack.getItem()).toString();
		if (itemStack.getCount() - (simulate ? usedStackSizes.getOrDefault(itemRegistryName, 0) : 0) >= amount) {
			AEItemKey key = AEItemKey.of(itemStack);
			if (key == null) {
				return;
			}
			var result = storage.extract(key, amount, simulate ? Actionable.SIMULATE : Actionable.MODULATE,
					new MachineSource(blockEntity.getActionHost()));
			if (simulate && result > 0) {
				usedStackSizes.put(itemRegistryName, usedStackSizes.getOrDefault(itemRegistryName, 0) + (int) result);
			} else if (result > 0 && snapshot != null) {
				// a real extraction already changed the network; keep this tick's snapshot exact (O(1))
				snapshot.remove(key, result);
			}
		}
	}

	@Override
	public ItemStack returnItemStack(ItemStack itemStack, SourceItem sourceItem) {
		MEStorage storage = getNetworkStorage();
		if (storage == null) {
			return itemStack;
		}
		AEItemKey key = AEItemKey.of(itemStack);
		if (key == null) {
			return itemStack;
		}
		var insertResult = storage.insert(key, itemStack.getCount(), Actionable.MODULATE,
				new MachineSource(blockEntity.getActionHost()));
		if (insertResult > 0) {
			itemStack.setCount(itemStack.getCount() - (int) insertResult);
			if (snapshot != null) {
				// keep this tick's snapshot exact after putting items back into the network
				snapshot.add(key, insertResult);
			}
		}
		return itemStack;
	}

	@Override
	public int getSlots() {
		// Culinary Compat fix: this provider has no slots - getStackInSlot() always returns EMPTY and
		// CFB never calls getSlots() on the scan path. Reporting the network size made every call copy
		// the whole network, and culinarycompat's own RecipeBook mixin calls this 4x per craftable recipe.
		return 0;
	}

	@Override
	public ItemStack getStackInSlot(int slot) {
		return ItemStack.EMPTY;
	}

	@Override
	public ItemStack returnItemStack(ItemStack itemStack) {
		return itemStack;
	}

	@Nullable
	@Override
	public SourceItem findSource(IngredientPredicate predicate, int maxAmount, List<IKitchenItemProvider> inventories,
			boolean requireBucket, boolean simulate) {
		KeyCounter stacks = snapshot();
		if (stacks != null) {
			if (predicate instanceof IngredientPredicateWithCache predicateWithItems) {
				for (var ingredient : predicateWithItems.getItems()) {
					var ingredientKey = AEItemKey.of(ingredient);
					var ingredientAmount = stacks.get(ingredientKey);
					if (ingredientAmount > 0 && predicate.test(ingredientKey.toStack((int) ingredientAmount),
							(int) ingredientAmount - getSimulatedUseCount(ingredient.getDescriptionId()))) {
						return new SourceItem(this, 0, ingredientKey.toStack((int) ingredientAmount).copy());
					}
				}
			}
		}
		return null;
	}

	@Nullable
	@Override
	public SourceItem findSourceAndMarkAsUsed(IngredientPredicate predicate, int maxAmount,
			List<IKitchenItemProvider> inventories, boolean requireBucket, boolean simulate) {
		SourceItem sourceItem = findSource(predicate, maxAmount, inventories, requireBucket, simulate);
		if (sourceItem != null) {
			useItemStack(sourceItem.getSourceStack(), Math.min(sourceItem.getSourceStack().getCount(), maxAmount),
					simulate, inventories, requireBucket);
		}
		return sourceItem;
	}

	@Override
	public void consumeSourceItem(SourceItem sourceItem, int maxAmount, List<IKitchenItemProvider> inventories,
			boolean requireContainer) {
		if (sourceItem.getSourceSlot() < 0) {
			return;
		}
		useItemStack(sourceItem.getSourceStack(), maxAmount, false, inventories, requireContainer);
	}

	@Override
	public void markAsUsed(SourceItem sourceItem, int maxAmount, List<IKitchenItemProvider> inventories,
			boolean requireBucket) {
		useItemStack(sourceItem.getSourceStack(), Math.min(sourceItem.getSourceStack().getCount(), maxAmount), true,
				inventories, requireBucket);
	}
}
