/*
 * This file is part of ViaBedrock - https://github.com/RaphiMC/ViaBedrock
 * Copyright (C) 2023-2026 RK_01/RaphiMC and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package net.raphimc.viabedrock.api.model.container;

import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.minecraft.item.HashedItem;
import com.viaversion.viaversion.api.protocol.packet.PacketWrapper;
import com.viaversion.viaversion.api.type.Types;
import com.viaversion.viaversion.libs.fastutil.ints.Int2ObjectMap;
import net.raphimc.viabedrock.ViaBedrock;
import net.raphimc.viabedrock.api.util.PacketFactory;
import net.raphimc.viabedrock.protocol.BedrockProtocol;
import net.raphimc.viabedrock.protocol.ServerboundBedrockPackets;
import net.raphimc.viabedrock.protocol.data.enums.bedrock.generated.ContainerEnumName;
import net.raphimc.viabedrock.protocol.data.enums.bedrock.generated.ContainerType;
import net.raphimc.viabedrock.protocol.data.enums.bedrock.generated.ItemStackNetResult;
import net.raphimc.viabedrock.protocol.data.enums.bedrock.generated.ItemStackRequestActionType;
import net.raphimc.viabedrock.protocol.data.enums.bedrock.generated.TextProcessingEventOrigin;
import net.raphimc.viabedrock.protocol.model.BedrockItem;
import net.raphimc.viabedrock.protocol.model.FullContainerName;
import net.raphimc.viabedrock.protocol.rewriter.ItemRewriter;
import net.raphimc.viabedrock.protocol.storage.GameSessionStorage;
import net.raphimc.viabedrock.protocol.storage.InventoryTracker;
import net.raphimc.viabedrock.protocol.types.BedrockTypes;

import java.util.*;
import java.util.logging.Level;

/**
 * Translates Java container clicks into Bedrock item stack requests (server authoritative inventory).
 * <p>
 * Instead of re-implementing every Java click mode, the state the Java client predicted after the click
 * (changed slots + carried item) is diffed against the tracked Bedrock state, and the difference is
 * expressed as Take/Place/Swap/Drop actions. Only one request is in flight at a time; further clicks are
 * queued until the server responded, so that the stack network ids used in the request are always known.
 */
public class ItemStackRequestManager {

    private static final long RESPONSE_TIMEOUT_MS = 3000;
    private static final int NO_ITEM = -1;

    private final UserConnection user;
    private final Deque<Click> queue = new ArrayDeque<>();
    private int nextRequestId = -1;
    private PendingRequest pendingRequest;

    public ItemStackRequestManager(final UserConnection user) {
        this.user = user;
    }

    public boolean isSupported(final Container view) {
        if (!this.user.get(GameSessionStorage.class).isInventoryServerAuthoritative()) {
            return false;
        }
        return view.type() == ContainerType.INVENTORY || view instanceof ChestContainer;
    }

    /**
     * @return false if the click could not be translated, in which case the Java client has to be resynced
     */
    public boolean handleClick(final Container view, final Int2ObjectMap<HashedItem> changedSlots, final HashedItem carriedItem) {
        final List<Target> targets = new ArrayList<>(changedSlots.size() + 1);
        for (Int2ObjectMap.Entry<HashedItem> entry : changedSlots.int2ObjectEntrySet()) {
            final SlotRef ref = this.resolveJavaSlot(view, entry.getIntKey());
            if (ref == null) {
                ViaBedrock.getPlatform().getLogger().log(Level.INFO, "Click in " + view.type() + " slot " + entry.getIntKey() + " is not supported yet");
                return false;
            }
            targets.add(new Target(ref, javaId(entry.getValue()), amount(entry.getValue())));
        }
        targets.add(new Target(this.cursorRef(), javaId(carriedItem), amount(carriedItem)));

        final Click click = new Click(view, targets);
        if (this.pendingRequest != null || !this.queue.isEmpty()) {
            this.queue.add(click);
            return true;
        }
        return this.process(click);
    }

    /**
     * Puts the cursor item back into the inventory (or drops it) when the Java client closes a container.
     */
    public void returnCursorItem() {
        if (!this.user.get(GameSessionStorage.class).isInventoryServerAuthoritative()) {
            return;
        }
        final InventoryTracker inventoryTracker = this.user.get(InventoryTracker.class);
        final BedrockItem cursorItem = inventoryTracker.getHudContainer().getItem(0);
        if (cursorItem.isEmpty()) {
            return;
        }
        this.queue.clear();

        final Container inventory = inventoryTracker.getInventoryContainer();
        final List<Target> targets = new ArrayList<>(2);
        targets.add(new Target(this.cursorRef(), NO_ITEM, 0));
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (inventory.getItem(slot).isEmpty()) {
                targets.add(new Target(this.inventoryRef(slot), this.javaId(cursorItem), cursorItem.amount()));
                break;
            }
        }
        // If there is no free slot, the diff turns into a drop of the cursor item
        if (this.pendingRequest != null) {
            this.queue.add(new Click(null, targets));
        } else if (this.process(new Click(null, targets))) {
            this.resyncJava(null); // The Java client clears the cursor itself, so tell it where the item went
        }
    }

    public void handleResponse(final int result, final int requestId, final List<ResponseContainer> containers) {
        if (this.pendingRequest == null || this.pendingRequest.requestId != requestId) {
            if (result == ItemStackNetResult.Success.getValue()) {
                this.applyResponse(containers);
            }
            return;
        }

        final PendingRequest request = this.pendingRequest;
        this.pendingRequest = null;
        if (result == ItemStackNetResult.Success.getValue()) {
            if (this.applyResponse(containers)) {
                this.resyncJava(request.view);
            }
            this.processQueue();
        } else {
            final ItemStackNetResult netResult = ItemStackNetResult.getByValue(result);
            ViaBedrock.getPlatform().getLogger().log(Level.WARNING, "Item stack request " + requestId + " was rejected by the server: " + (netResult != null ? netResult : result));
            this.rollback(request);
        }
    }

    public void tick() {
        if (this.pendingRequest != null && System.currentTimeMillis() - this.pendingRequest.sentTime > RESPONSE_TIMEOUT_MS) {
            ViaBedrock.getPlatform().getLogger().log(Level.WARNING, "Item stack request " + this.pendingRequest.requestId + " timed out");
            final PendingRequest request = this.pendingRequest;
            this.pendingRequest = null;
            this.rollback(request);
        }
    }

    public void onContainerClosed() {
        if (!this.queue.isEmpty()) {
            this.queue.clear();
            this.resyncJava(null);
        }
    }

    private void processQueue() {
        while (this.pendingRequest == null && !this.queue.isEmpty()) {
            final Click click = this.queue.poll();
            if (!this.process(click)) {
                this.queue.clear();
                this.resyncJava(click.view);
                return;
            }
        }
    }

    private boolean process(final Click click) {
        final Map<SlotRef, BedrockItem> state = new LinkedHashMap<>();
        for (Target target : click.targets) {
            state.put(target.ref, target.ref.container.getItem(target.ref.slot).copy());
        }

        final List<Action> actions = this.computeActions(click.targets, state);
        if (actions == null) {
            ViaBedrock.getPlatform().getLogger().log(Level.INFO, "Could not translate click into item stack actions: " + click.targets);
            return false;
        }
        if (actions.isEmpty()) {
            return true;
        }

        // Verify that the simulated state matches what the Java client predicted
        for (Target target : click.targets) {
            final BedrockItem item = state.get(target.ref);
            if (this.javaId(item) != target.javaId || (target.javaId != NO_ITEM && item.amount() != target.amount)) {
                ViaBedrock.getPlatform().getLogger().log(Level.INFO, "Simulated click result does not match the Java client (" + target + " vs " + item + ")");
                return false;
            }
        }

        final int requestId = this.nextRequestId;
        this.nextRequestId -= 2;

        final PacketWrapper itemStackRequest = PacketWrapper.create(ServerboundBedrockPackets.ITEM_STACK_REQUEST, this.user);
        itemStackRequest.write(BedrockTypes.UNSIGNED_VAR_INT, 1); // request count
        itemStackRequest.write(BedrockTypes.VAR_INT, requestId); // request id
        itemStackRequest.write(BedrockTypes.UNSIGNED_VAR_INT, actions.size()); // action count
        for (Action action : actions) {
            action.write(itemStackRequest);
        }
        itemStackRequest.write(BedrockTypes.UNSIGNED_VAR_INT, 0); // filter strings
        itemStackRequest.write(BedrockTypes.INT_LE, TextProcessingEventOrigin.unknown.getValue()); // text processing event origin

        final PendingRequest pendingRequest = new PendingRequest(requestId, System.currentTimeMillis(), click.view, this.snapshot());
        itemStackRequest.sendToServer(BedrockProtocol.class);
        this.pendingRequest = pendingRequest;

        for (Map.Entry<SlotRef, BedrockItem> entry : state.entrySet()) {
            final SlotRef ref = entry.getKey();
            if (!entry.getValue().equals(ref.container.getItem(ref.slot))) {
                ref.container.setItem(ref.slot, entry.getValue());
            }
        }
        return true;
    }

    private List<Action> computeActions(final List<Target> targets, final Map<SlotRef, BedrockItem> state) {
        final List<Action> actions = new ArrayList<>();

        // Full swap between two slots (e.g. clicking a different item with the cursor, number keys, offhand swap)
        final List<Target> changed = new ArrayList<>();
        for (Target target : targets) {
            final BedrockItem item = state.get(target.ref);
            if (this.javaId(item) != target.javaId || (target.javaId != NO_ITEM && item.amount() != target.amount)) {
                changed.add(target);
            }
        }
        if (changed.isEmpty()) {
            return actions;
        }
        if (changed.size() == 2) {
            final Target a = changed.get(0);
            final Target b = changed.get(1);
            final BedrockItem itemA = state.get(a.ref);
            final BedrockItem itemB = state.get(b.ref);
            if (!itemA.isEmpty() && !itemB.isEmpty() && itemA.isDifferent(itemB)
                    && this.javaId(itemA) == b.javaId && itemA.amount() == b.amount
                    && this.javaId(itemB) == a.javaId && itemB.amount() == a.amount) {
                actions.add(new Action(ItemStackRequestActionType.Swap, 0, a.ref, itemA, b.ref, itemB));
                state.put(a.ref, itemB);
                state.put(b.ref, itemA);
                return actions;
            }
        }

        final List<Delta> outs = new ArrayList<>();
        final List<Delta> ins = new ArrayList<>();
        for (Target target : changed) {
            final BedrockItem item = state.get(target.ref);
            final int oldId = this.javaId(item);
            final int oldAmount = oldId == NO_ITEM ? 0 : item.amount();
            if (oldId == target.javaId) {
                final int delta = target.amount - oldAmount;
                if (delta < 0) {
                    outs.add(new Delta(target.ref, oldId, -delta));
                } else if (delta > 0) {
                    ins.add(new Delta(target.ref, oldId, delta));
                }
            } else {
                if (oldId != NO_ITEM) {
                    outs.add(new Delta(target.ref, oldId, oldAmount));
                }
                if (target.javaId != NO_ITEM) {
                    ins.add(new Delta(target.ref, target.javaId, target.amount));
                }
            }
        }

        // Pair item sources with item destinations
        final List<Transfer> transfers = new ArrayList<>();
        for (Delta in : ins) {
            for (Delta out : outs) {
                if (in.amount == 0) {
                    break;
                }
                if (out.javaId != in.javaId || out.amount == 0 || out.ref.equals(in.ref)) {
                    continue;
                }
                final int amount = Math.min(in.amount, out.amount);
                transfers.add(new Transfer(out.ref, in.ref, amount));
                in.amount -= amount;
                out.amount -= amount;
            }
            if (in.amount > 0) { // Items would have to be created out of nothing (crafting, creative, ...)
                return null;
            }
        }

        // Leftover sources are dropped (Q key, clicking outside of the window)
        for (Delta out : outs) {
            if (out.amount > 0) {
                final BedrockItem item = state.get(out.ref);
                actions.add(new Action(ItemStackRequestActionType.Drop, out.amount, out.ref, item, null, null));
                state.put(out.ref, this.remove(item, out.amount));
            }
        }

        // Execute transfers in an order where the destination slot is always empty or holds the same item
        while (!transfers.isEmpty()) {
            boolean progress = false;
            for (Iterator<Transfer> it = transfers.iterator(); it.hasNext(); ) {
                final Transfer transfer = it.next();
                final BedrockItem source = state.get(transfer.source);
                final BedrockItem destination = state.get(transfer.destination);
                if (!destination.isEmpty() && this.javaId(destination) != this.javaId(source)) {
                    continue;
                }
                final ItemStackRequestActionType type = transfer.destination.name.name() == ContainerEnumName.CursorContainer ? ItemStackRequestActionType.Take : ItemStackRequestActionType.Place;
                actions.add(new Action(type, transfer.amount, transfer.source, source, transfer.destination, destination));

                final BedrockItem newDestination;
                if (destination.isEmpty()) {
                    newDestination = source.copy();
                    newDestination.setAmount(transfer.amount);
                    if (transfer.amount != source.amount()) {
                        newDestination.setNetId(null); // Server assigns a new stack network id
                    }
                } else {
                    newDestination = destination.copy();
                    newDestination.setAmount(destination.amount() + transfer.amount);
                }
                state.put(transfer.destination, newDestination);
                state.put(transfer.source, this.remove(source, transfer.amount));
                it.remove();
                progress = true;
            }
            if (!progress) {
                return null;
            }
        }
        return actions;
    }

    private boolean applyResponse(final List<ResponseContainer> containers) {
        boolean mismatch = false;
        for (ResponseContainer responseContainer : containers) {
            for (ResponseSlot responseSlot : responseContainer.slots) {
                final SlotRef ref = this.resolveBedrockSlot(responseContainer.name, responseSlot.slot);
                if (ref == null) {
                    continue;
                }
                final BedrockItem item = ref.container.getItem(ref.slot);
                if (responseSlot.count == 0) {
                    if (!item.isEmpty()) {
                        ref.container.setItem(ref.slot, BedrockItem.empty());
                        mismatch = true;
                    }
                } else if (item.isEmpty()) {
                    // We don't know which item the server put there, the server will usually send an InventorySlot packet
                    mismatch = true;
                } else {
                    final BedrockItem newItem = item.copy();
                    if (newItem.amount() != responseSlot.count) {
                        mismatch = true;
                    }
                    newItem.setAmount(responseSlot.count);
                    newItem.setNetId(responseSlot.stackNetworkId);
                    ref.container.setItem(ref.slot, newItem);
                }
            }
        }
        return mismatch;
    }

    private void rollback(final PendingRequest request) {
        for (Map.Entry<Container, BedrockItem[]> entry : request.snapshot.entrySet()) {
            final Container container = entry.getKey();
            final BedrockItem[] items = entry.getValue();
            for (int i = 0; i < items.length && i < container.size(); i++) {
                if (!items[i].equals(container.getItem(i))) {
                    container.setItem(i, items[i]);
                }
            }
        }
        this.queue.clear();
        this.resyncJava(request.view);
    }

    private void resyncJava(final Container view) {
        final InventoryTracker inventoryTracker = this.user.get(InventoryTracker.class);
        final Container current = inventoryTracker.getCurrentContainer();
        if (current != null && current.type() != ContainerType.INVENTORY) {
            PacketFactory.sendJavaContainerSetContent(this.user, current);
        }
        PacketFactory.sendJavaContainerSetContent(this.user, inventoryTracker.getInventoryContainer());
    }

    private Map<Container, BedrockItem[]> snapshot() {
        final InventoryTracker inventoryTracker = this.user.get(InventoryTracker.class);
        final Map<Container, BedrockItem[]> snapshot = new IdentityHashMap<>();
        final List<Container> containers = new ArrayList<>(List.of(inventoryTracker.getInventoryContainer(), inventoryTracker.getArmorContainer(), inventoryTracker.getOffhandContainer(), inventoryTracker.getHudContainer()));
        final Container current = inventoryTracker.getCurrentContainer();
        if (current != null && current.type() != ContainerType.INVENTORY) {
            containers.add(current);
        }
        for (Container container : containers) {
            final BedrockItem[] items = container.getItems();
            for (int i = 0; i < items.length; i++) {
                items[i] = items[i].copy();
            }
            snapshot.put(container, items);
        }
        return snapshot;
    }

    private SlotRef resolveJavaSlot(final Container view, final int javaSlot) {
        final InventoryTracker inventoryTracker = this.user.get(InventoryTracker.class);
        if (view.type() == ContainerType.INVENTORY) {
            if (javaSlot >= 1 && javaSlot <= 4) {
                return new SlotRef(inventoryTracker.getHudContainer(), 27 + javaSlot, new FullContainerName(ContainerEnumName.CraftingInputContainer, null), 27 + javaSlot);
            } else if (javaSlot >= 5 && javaSlot <= 8) {
                return new SlotRef(inventoryTracker.getArmorContainer(), javaSlot - 5, new FullContainerName(ContainerEnumName.ArmorContainer, null), javaSlot - 5);
            } else if (javaSlot >= 9 && javaSlot <= 35) {
                return this.inventoryRef(javaSlot);
            } else if (javaSlot >= 36 && javaSlot <= 44) {
                return this.inventoryRef(javaSlot - 36);
            } else if (javaSlot == 45) {
                return new SlotRef(inventoryTracker.getOffhandContainer(), 0, new FullContainerName(ContainerEnumName.OffhandContainer, null), 1);
            }
            return null; // Crafting result and unknown slots are not supported yet
        } else {
            final int size = view.size();
            if (javaSlot >= 0 && javaSlot < size) {
                return new SlotRef(view, javaSlot, new FullContainerName(this.containerName(view), null), javaSlot);
            }
            final int inventorySlot = javaSlot - size;
            if (inventorySlot >= 0 && inventorySlot < 27) {
                return this.inventoryRef(9 + inventorySlot);
            } else if (inventorySlot >= 27 && inventorySlot < 36) {
                return this.inventoryRef(inventorySlot - 27);
            }
            return null;
        }
    }

    private SlotRef resolveBedrockSlot(final FullContainerName name, final int slot) {
        final InventoryTracker inventoryTracker = this.user.get(InventoryTracker.class);
        if (name == null || name.name() == null) {
            return null;
        }
        return switch (name.name()) {
            case CursorContainer -> this.cursorRef();
            case HotbarContainer, InventoryContainer, CombinedHotbarAndInventoryContainer -> slot >= 0 && slot < 36 ? this.inventoryRef(slot) : null;
            case CraftingInputContainer -> slot >= 0 && slot < inventoryTracker.getHudContainer().size() ? new SlotRef(inventoryTracker.getHudContainer(), slot, name, slot) : null;
            case ArmorContainer -> slot >= 0 && slot < inventoryTracker.getArmorContainer().size() ? new SlotRef(inventoryTracker.getArmorContainer(), slot, name, slot) : null;
            case OffhandContainer -> new SlotRef(inventoryTracker.getOffhandContainer(), 0, name, 1);
            case LevelEntityContainer, BarrelContainer, ShulkerBoxContainer -> {
                final Container current = inventoryTracker.getCurrentContainer();
                if (current != null && current.type() != ContainerType.INVENTORY && slot >= 0 && slot < current.size()) {
                    yield new SlotRef(current, slot, name, slot);
                }
                yield null;
            }
            default -> null;
        };
    }

    private ContainerEnumName containerName(final Container container) {
        return ContainerEnumName.LevelEntityContainer;
    }

    private SlotRef cursorRef() {
        return new SlotRef(this.user.get(InventoryTracker.class).getHudContainer(), 0, new FullContainerName(ContainerEnumName.CursorContainer, null), 0);
    }

    private SlotRef inventoryRef(final int slot) {
        final ContainerEnumName name = slot < 9 ? ContainerEnumName.HotbarContainer : ContainerEnumName.InventoryContainer;
        return new SlotRef(this.user.get(InventoryTracker.class).getInventoryContainer(), slot, new FullContainerName(name, null), slot);
    }

    private BedrockItem remove(final BedrockItem item, final int amount) {
        if (item.amount() <= amount) {
            return BedrockItem.empty();
        }
        final BedrockItem newItem = item.copy();
        newItem.setAmount(item.amount() - amount);
        return newItem;
    }

    private int javaId(final BedrockItem item) {
        if (item == null || item.isEmpty()) {
            return NO_ITEM;
        }
        return this.user.get(ItemRewriter.class).javaItem(item).identifier();
    }

    private static int javaId(final HashedItem item) {
        return item == null || item.isEmpty() ? NO_ITEM : item.identifier();
    }

    private static int amount(final HashedItem item) {
        return item == null || item.isEmpty() ? 0 : item.amount();
    }

    private record SlotRef(Container container, int slot, FullContainerName name, int requestSlot) {

        @Override
        public String toString() {
            return this.name.name() + "#" + this.requestSlot;
        }

        @Override
        public boolean equals(final Object o) {
            return o instanceof SlotRef other && other.container == this.container && other.slot == this.slot;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this.container) * 31 + this.slot;
        }

    }

    private record Target(SlotRef ref, int javaId, int amount) {
    }

    private record Click(Container view, List<Target> targets) {
    }

    private record Transfer(SlotRef source, SlotRef destination, int amount) {
    }

    private record PendingRequest(int requestId, long sentTime, Container view, Map<Container, BedrockItem[]> snapshot) {
    }

    private static final class Delta {

        private final SlotRef ref;
        private final int javaId;
        private int amount;

        private Delta(final SlotRef ref, final int javaId, final int amount) {
            this.ref = ref;
            this.javaId = javaId;
            this.amount = amount;
        }

    }

    private record Action(ItemStackRequestActionType type, int amount, SlotRef source, BedrockItem sourceItem, SlotRef destination, BedrockItem destinationItem) {

        private void write(final PacketWrapper wrapper) {
            // Actions are serialized as a variant: variant index, then the action type, then the payload.
            // The variant list leaves out the two removed container actions (7 and 8), so indices above them are shifted.
            final int actionType = this.type.getValue();
            wrapper.write(BedrockTypes.UNSIGNED_VAR_INT, actionType > 8 ? actionType - 2 : actionType); // variant index
            wrapper.write(Types.BYTE, (byte) actionType); // action type
            switch (this.type) {
                case Take, Place -> {
                    wrapper.write(Types.BYTE, (byte) this.amount); // amount
                    writeSlot(wrapper, this.source, this.sourceItem); // source
                    writeSlot(wrapper, this.destination, this.destinationItem); // destination
                }
                case Swap -> {
                    writeSlot(wrapper, this.source, this.sourceItem); // source
                    writeSlot(wrapper, this.destination, this.destinationItem); // destination
                }
                case Drop -> {
                    wrapper.write(Types.BYTE, (byte) this.amount); // amount
                    writeSlot(wrapper, this.source, this.sourceItem); // source
                    wrapper.write(Types.BOOLEAN, false); // randomly
                }
                default -> throw new IllegalStateException("Unhandled action type: " + this.type);
            }
        }

        private static void writeSlot(final PacketWrapper wrapper, final SlotRef ref, final BedrockItem item) {
            wrapper.write(BedrockTypes.FULL_CONTAINER_NAME, ref.name); // container name
            wrapper.write(Types.BYTE, (byte) ref.requestSlot); // slot
            wrapper.write(BedrockTypes.INT_LE, item == null || item.isEmpty() || item.netId() == null ? 0 : item.netId()); // stack network id variant
        }

    }

    public record ResponseContainer(FullContainerName name, List<ResponseSlot> slots) {
    }

    public record ResponseSlot(int slot, int count, int stackNetworkId) {
    }

}
