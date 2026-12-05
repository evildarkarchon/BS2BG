package com.asdasfa.jbs2bg.workbench;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.fx.FxTestToolkit;

import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Control;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.MultipleSelectionModel;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mechanism tests for the shared UIA list helper (#127 §7, #147): the no-op {@code setAll} guard, the keyed single
 * child guard used by the severity icon hosts, empty-to-populated ListView node replacement with focus capture,
 * identity-preserving selection reconciliation for ListView and TableView, and uniform KEY_TYPED type-ahead wiring.
 * The Windows UIA outcome these mechanisms protect is proven only by the packaged Tier 3 smoke run.
 */
class UiaListHelperTest {

    /** Unchanged content fires no list change; changed content is replaced in one atomic change. */
    @Test
    void setAllIfChangedReplacesOnlyChangedContent() {
        ObservableList<String> items = FXCollections.observableArrayList("Alpha", "Beta");
        List<Object> changes = new ArrayList<>();
        items.addListener((ListChangeListener<String>) changes::add);

        assertFalse(UiaListHelper.setAllIfChanged(items, List.of("Alpha", "Beta")));
        assertEquals(List.of(), changes);

        assertTrue(UiaListHelper.setAllIfChanged(items, List.of("Beta", "Alpha")));
        assertEquals(List.of("Beta", "Alpha"), items);
        assertEquals(1, changes.size(), "a reorder must replace atomically");

        assertTrue(UiaListHelper.setAllIfChanged(items, List.of()));
        assertEquals(List.of(), items);
        assertFalse(UiaListHelper.setAllIfChanged(items, List.of()));
        assertEquals(2, changes.size());
    }

    /** The guard compares by element equality and tolerates null elements, as ComboBox items may hold. */
    @Test
    void setAllIfChangedComparesElementsByEqualityIncludingNulls() {
        ObservableList<String> items = FXCollections.observableArrayList("Alpha", null);
        List<Object> changes = new ArrayList<>();
        items.addListener((ListChangeListener<String>) changes::add);

        assertFalse(UiaListHelper.setAllIfChanged(items, java.util.Arrays.asList(new String("Alpha"), null)));
        assertTrue(UiaListHelper.setAllIfChanged(items, java.util.Arrays.asList("Alpha", "Beta")));
        assertEquals(1, changes.size());
    }

    /** A keyed child is rebuilt only when its key changes, so a same-severity re-render keeps the icon node. */
    @Test
    void keyedChildIsRebuiltOnlyWhenItsKeyChanges() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            StackPane host = new StackPane();
            List<String> built = new ArrayList<>();
            List<Object> changes = new ArrayList<>();
            host.getChildren().addListener((ListChangeListener<Node>) changes::add);

            assertTrue(UiaListHelper.setKeyedChildIfChanged(host.getChildren(), "success", key -> {
                built.add(key);
                return new Label(key);
            }));
            Node first = host.getChildren().getFirst();

            assertFalse(UiaListHelper.setKeyedChildIfChanged(host.getChildren(), "success", key -> {
                built.add(key);
                return new Label(key);
            }));
            assertSame(first, host.getChildren().getFirst());
            assertEquals(1, changes.size());

            assertTrue(UiaListHelper.setKeyedChildIfChanged(host.getChildren(), "warning", key -> {
                built.add(key);
                return new Label(key);
            }));
            assertEquals(List.of("success", "warning"), built);
            assertEquals(1, host.getChildren().size());
            assertEquals("warning", ((Label) host.getChildren().getFirst()).getText());
            assertEquals(2, changes.size());
        });
    }

    /**
     * A child the helper did not key (for example one placed by FXML) never counts as matching, so the first
     * render always installs a keyed node.
     */
    @Test
    void unkeyedChildIsAlwaysReplaced() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            StackPane host = new StackPane(new Label("success"));

            assertTrue(UiaListHelper.setKeyedChildIfChanged(host.getChildren(), "success", Label::new));
            assertFalse(UiaListHelper.setKeyedChildIfChanged(host.getChildren(), "success", Label::new));
        });
    }

    /**
     * The first reconcile fills the list it is given in place, even when that list starts empty: only a list that
     * was already rendered empty has a stale accessibility subtree to discard.
     */
    @Test
    void firstReconcileFillsTheOriginalListInPlace() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            Fixture fixture = new Fixture(node -> false);

            fixture.list.reconcile(List.of("Alpha"));

            assertSame(fixture.original, fixture.current.get());
            assertEquals(List.of("Alpha"), fixture.original.getItems());
            assertEquals(0, fixture.adopted.size());
        });
    }

    /**
     * Refilling a rendered empty list swaps a fresh node into the same position of its owner, adopts it before it
     * is filled, and leaves the stale node detached.
     */
    @Test
    void emptyToPopulatedRefillReplacesTheNodeAtTheSamePosition() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            Fixture fixture = new Fixture(node -> false);
            fixture.list.reconcile(List.of());

            fixture.list.reconcile(List.of("Alpha", "Beta"));

            ListView<String> replacement = fixture.current.get();
            assertNotSame(fixture.original, replacement);
            assertNull(fixture.original.getParent(), "the stale empty node must leave the scene graph");
            assertSame(fixture.owner, replacement.getParent());
            assertEquals(1, fixture.owner.getChildren().indexOf(replacement));
            assertEquals(List.of(replacement), fixture.adopted);
            assertEquals(List.of(0), fixture.itemsSeenOnAdopt, "adoption must happen before the refill");
            assertEquals(List.of("Alpha", "Beta"), replacement.getItems());
        });
    }

    /**
     * Only the empty-to-populated transition replaces the node: a membership change, a clear, and an unchanged
     * re-render all reuse the current list, and the unchanged one fires no list change.
     */
    @Test
    void onlyTheEmptyToPopulatedTransitionReplacesTheNode() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            Fixture fixture = new Fixture(node -> false);
            fixture.list.reconcile(List.of("Alpha"));
            List<Object> changes = new ArrayList<>();
            fixture.original.getItems().addListener((ListChangeListener<String>) changes::add);

            fixture.list.reconcile(List.of("Alpha"));
            assertEquals(List.of(), changes);
            fixture.list.reconcile(List.of("Alpha", "Beta"));
            fixture.list.reconcile(List.of());
            fixture.list.reconcile(List.of());

            assertSame(fixture.original, fixture.current.get());
            assertEquals(2, changes.size());
            assertEquals(0, fixture.adopted.size());

            fixture.list.reconcile(List.of("Gamma"));
            assertNotSame(fixture.original, fixture.current.get());
        });
    }

    /**
     * The focus capture happens before the swap: a replaced list that owned focus hands it to its replacement, and
     * one that did not leaves focus where it was.
     */
    @Test
    void refillMovesFocusToTheReplacementOnlyWhenTheReplacedListOwnedIt() throws Exception {
        AtomicReference<Stage> stageHolder = new AtomicReference<>();
        try {
            FxTestToolkit.runOnFxThread(() -> {
                Fixture fixture = new Fixture(node -> node.getScene() != null
                        && node.getScene().getFocusOwner() == node);
                Stage stage = new Stage();
                stage.setScene(new Scene(fixture.owner, 300.0, 300.0));
                stage.show();
                stageHolder.set(stage);
                fixture.list.reconcile(List.of());
                fixture.original.requestFocus();
                assertSame(fixture.original, stage.getScene().getFocusOwner());

                fixture.list.reconcile(List.of("Alpha"));

                assertSame(fixture.current.get(), stage.getScene().getFocusOwner());

                Button elsewhere = fixture.before;
                fixture.list.reconcile(List.of());
                elsewhere.requestFocus();
                fixture.list.reconcile(List.of("Beta"));

                assertSame(elsewhere, stage.getScene().getFocusOwner());
            });
        } finally {
            FxTestToolkit.runOnFxThread(() -> {
                if (stageHolder.get() != null)
                    stageHolder.get().close();
            });
        }
    }

    /** A list that has left its declared owner is an invariant breach, reported with the caller's wording. */
    @Test
    void refillFailsWhenTheOwnerNoLongerHoldsTheList() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            Fixture fixture = new Fixture(node -> false);
            fixture.list.reconcile(List.of());
            fixture.owner.getChildren().remove(fixture.original);

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> fixture.list.reconcile(List.of("Alpha")));
            assertEquals("Test owner no longer owns the test list", failure.getMessage());
        });
    }

    /**
     * Selection reconciliation on a ListView is a zero-event no-op when empty or already matching, switches cleanly
     * via clearAndSelect without an intermediate null, re-selects after index movement or snapshot replacement, and
     * clears when desired is empty or absent.
     */
    @Test
    void reconcileSelectionOnListViewPreservesMatchingSelectionAndUpdatesChanges() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            ListView<SnapshotRow> listView = new ListView<>();
            assertReconcileSelectionContract(listView.getSelectionModel(), listView.getItems(),
                    desired -> UiaListHelper.reconcileSelection(listView, desired, SnapshotRow::id));

            // ListView clears selection on a same-instance setAll reorder, so reconcileSelection must re-select it.
            SnapshotRow first = new SnapshotRow("first");
            SnapshotRow second = new SnapshotRow("second");
            listView.getItems().setAll(first, second);
            assertTrue(UiaListHelper.reconcileSelection(listView, Optional.of("second"), SnapshotRow::id));
            listView.getItems().setAll(second, first);
            assertTrue(UiaListHelper.reconcileSelection(listView, Optional.of("second"), SnapshotRow::id));
            assertEquals(0, listView.getSelectionModel().getSelectedIndex());
            assertSame(second, listView.getSelectionModel().getSelectedItem());
        });
    }

    /**
     * Selection reconciliation on a TableView obeys the same no-op, clean-switch, reorder/snapshot re-select, and
     * clear contract as ListView.
     */
    @Test
    void reconcileSelectionOnTableViewPreservesMatchingSelectionAndUpdatesChanges() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            TableView<SnapshotRow> tableView = new TableView<>();
            assertReconcileSelectionContract(tableView.getSelectionModel(), tableView.getItems(),
                    desired -> UiaListHelper.reconcileSelection(tableView, desired, SnapshotRow::id));
        });
    }

    /** Selection reconciliation rejects null control, desired Optional, or identity extractor. */
    @Test
    void reconcileSelectionRejectsNullArguments() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            ListView<SnapshotRow> listView = new ListView<>();
            TableView<SnapshotRow> tableView = new TableView<>();
            assertThrows(NullPointerException.class,
                    () -> UiaListHelper.reconcileSelection((ListView<SnapshotRow>) null, Optional.empty(), SnapshotRow::id));
            assertThrows(NullPointerException.class,
                    () -> UiaListHelper.reconcileSelection(listView, null, SnapshotRow::id));
            assertThrows(NullPointerException.class,
                    () -> UiaListHelper.reconcileSelection(listView, Optional.empty(), null));
            assertThrows(NullPointerException.class,
                    () -> UiaListHelper.reconcileSelection((TableView<SnapshotRow>) null, Optional.empty(), SnapshotRow::id));
            assertThrows(NullPointerException.class,
                    () -> UiaListHelper.reconcileSelection(tableView, null, SnapshotRow::id));
            assertThrows(NullPointerException.class,
                    () -> UiaListHelper.reconcileSelection(tableView, Optional.empty(), null));
        });
    }

    /**
     * Type-ahead dispatches and consumes single printable non-whitespace characters, while ignoring embedded
     * TextInputControl targets, Ctrl/Alt/Meta modifiers, ISO control characters, whitespace, and non-single payloads
     * without consuming them.
     */
    @Test
    void installTypeAheadDispatchesPrintableCharsAndIgnoresEditorsModifiersControlAndWhitespace() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            TestControl host = new TestControl();
            TextField inlineEditor = new TextField();
            host.addChild(inlineEditor);

            List<Character> typed = new ArrayList<>();
            List<KeyEvent> unconsumedOnHost = new ArrayList<>();
            List<KeyEvent> unconsumedOnEditor = new ArrayList<>();
            UiaListHelper.installTypeAhead(host, typed::add);
            host.addEventHandler(KeyEvent.KEY_TYPED, unconsumedOnHost::add);
            inlineEditor.addEventHandler(KeyEvent.KEY_TYPED, unconsumedOnEditor::add);

            // Printable non-whitespace characters without Ctrl/Alt/Meta are dispatched and consumed.
            Event.fireEvent(host, keyTyped(host, "a", false, false, false));
            Event.fireEvent(host, keyTyped(host, "Z", false, false, false));
            Event.fireEvent(host, keyTyped(host, "7", false, false, false));
            assertEquals(List.of('a', 'Z', '7'), typed);
            assertEquals(0, unconsumedOnHost.size());

            // Events targeting a TextInputControl descendant pass through untouched.
            Event.fireEvent(inlineEditor, keyTyped(inlineEditor, "b", false, false, false));
            assertEquals(List.of('a', 'Z', '7'), typed);
            assertEquals(1, unconsumedOnEditor.size());

            // Ctrl, Alt, and Meta modified events are ignored without consuming.
            unconsumedOnHost.clear();
            Event.fireEvent(host, keyTyped(host, "c", true, false, false));
            Event.fireEvent(host, keyTyped(host, "d", false, true, false));
            Event.fireEvent(host, keyTyped(host, "e", false, false, true));
            assertEquals(List.of('a', 'Z', '7'), typed);
            assertEquals(3, unconsumedOnHost.size());

            // ISO control characters, whitespace, empty, and multi-character payloads are ignored without consuming.
            unconsumedOnHost.clear();
            Event.fireEvent(host, keyTyped(host, "\u001b", false, false, false));
            Event.fireEvent(host, keyTyped(host, "\b", false, false, false));
            Event.fireEvent(host, keyTyped(host, "\r", false, false, false));
            Event.fireEvent(host, keyTyped(host, "\n", false, false, false));
            Event.fireEvent(host, keyTyped(host, " ", false, false, false));
            Event.fireEvent(host, keyTyped(host, "\t", false, false, false));
            Event.fireEvent(host, keyTyped(host, "", false, false, false));
            Event.fireEvent(host, keyTyped(host, "ab", false, false, false));
            assertEquals(List.of('a', 'Z', '7'), typed);
            assertEquals(8, unconsumedOnHost.size());
        });
    }

    /** Type-ahead installation rejects a null control or null callback. */
    @Test
    void installTypeAheadRejectsNullArguments() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            ListView<String> listView = new ListView<>();
            assertThrows(NullPointerException.class, () -> UiaListHelper.installTypeAhead(null, ch -> {}));
            assertThrows(NullPointerException.class, () -> UiaListHelper.installTypeAhead(listView, null));
        });
    }

    /** Verifies the shared selection-reconciliation contract against one control's selection model and items. */
    private static void assertReconcileSelectionContract(MultipleSelectionModel<SnapshotRow> selectionModel,
                                                         ObservableList<SnapshotRow> items,
                                                         Function<Optional<String>, Boolean> reconcile) {
        SnapshotRow alpha = new SnapshotRow("alpha");
        SnapshotRow beta = new SnapshotRow("beta");
        items.setAll(alpha, beta);

        List<Integer> indexChanges = new ArrayList<>();
        List<SnapshotRow> itemChanges = new ArrayList<>();
        List<Object> selectedListChanges = new ArrayList<>();
        selectionModel.selectedIndexProperty().addListener((obs, prev, next) -> indexChanges.add(next.intValue()));
        selectionModel.selectedItemProperty().addListener((obs, prev, next) -> itemChanges.add(next));
        selectionModel.getSelectedItems().addListener((ListChangeListener<SnapshotRow>) selectedListChanges::add);

        assertFalse(reconcile.apply(Optional.empty()));
        assertFalse(reconcile.apply(Optional.of("missing")));
        assertTrue(selectionModel.isEmpty());
        assertEquals(List.of(), indexChanges);
        assertEquals(List.of(), itemChanges);
        assertEquals(List.of(), selectedListChanges);

        assertTrue(reconcile.apply(Optional.of("alpha")));
        assertEquals(0, selectionModel.getSelectedIndex());
        assertSame(alpha, selectionModel.getSelectedItem());

        indexChanges.clear();
        itemChanges.clear();
        selectedListChanges.clear();
        assertFalse(reconcile.apply(Optional.of("alpha")));
        assertEquals(List.of(), indexChanges);
        assertEquals(List.of(), itemChanges);
        assertEquals(List.of(), selectedListChanges);

        assertTrue(reconcile.apply(Optional.of("beta")));
        assertEquals(1, selectionModel.getSelectedIndex());
        assertSame(beta, selectionModel.getSelectedItem());
        assertEquals(List.of(1), indexChanges);
        assertEquals(List.of(beta), itemChanges);

        SnapshotRow betaMoved = new SnapshotRow("beta");
        items.setAll(betaMoved, alpha);
        assertTrue(reconcile.apply(Optional.of("beta")));
        assertEquals(0, selectionModel.getSelectedIndex());
        assertSame(betaMoved, selectionModel.getSelectedItem());

        SnapshotRow betaFresh = new SnapshotRow("beta");
        items.setAll(betaFresh, alpha);
        assertTrue(reconcile.apply(Optional.of("beta")));
        assertEquals(0, selectionModel.getSelectedIndex());
        assertSame(betaFresh, selectionModel.getSelectedItem());

        items.setAll(alpha, betaFresh);
        boolean drifted = selectionModel.getSelectedIndex() != 1 || selectionModel.getSelectedItem() != betaFresh;
        assertEquals(drifted, reconcile.apply(Optional.of("beta")));
        assertEquals(1, selectionModel.getSelectedIndex());
        assertSame(betaFresh, selectionModel.getSelectedItem());

        assertTrue(reconcile.apply(Optional.of("missing")));
        assertTrue(selectionModel.isEmpty());
        assertEquals(-1, selectionModel.getSelectedIndex());
        assertNull(selectionModel.getSelectedItem());
        assertFalse(reconcile.apply(Optional.of("missing")));

        assertTrue(reconcile.apply(Optional.of("alpha")));
        assertEquals(0, selectionModel.getSelectedIndex());
        assertSame(alpha, selectionModel.getSelectedItem());
        assertTrue(reconcile.apply(Optional.empty()));
        assertTrue(selectionModel.isEmpty());
        assertFalse(reconcile.apply(Optional.empty()));
    }

    /** Builds one synthetic KEY_TYPED event targeting {@code target}. */
    private static KeyEvent keyTyped(Node target, String character, boolean controlDown, boolean altDown,
                                     boolean metaDown) {
        return new KeyEvent(target, target, KeyEvent.KEY_TYPED, character, "", KeyCode.UNDEFINED,
                false, controlDown, altDown, metaDown);
    }

    /** Immutable row whose logical identity is {@code id} while distinct instances represent fresh snapshots. */
    private static final class SnapshotRow {
        private final String id;

        private SnapshotRow(String id) {
            this.id = id;
        }

        private String id() {
            return id;
        }
    }

    /** Minimal Control host that attaches a child node without needing a skin or Stage. */
    private static final class TestControl extends Control {
        private void addChild(Node child) {
            getChildren().add(child);
        }
    }

    /** One owner with a list between two siblings, wired to the helper the way the Workbench wires its lists. */
    private static final class Fixture {
        private final Button before = new Button("before");
        private final ListView<String> original = new ListView<>();
        private final VBox owner = new VBox(before, original, new Button("after"));
        private final AtomicReference<ListView<String>> current = new AtomicReference<>(original);
        private final List<ListView<String>> adopted = new ArrayList<>();
        private final List<Integer> itemsSeenOnAdopt = new ArrayList<>();
        private final UiaListHelper.RefillingList<String> list;

        /** Wires a refilling list whose adoption records the replacement and its item count at that moment. */
        private Fixture(java.util.function.Predicate<Node> ownsSceneFocus) {
            list = new UiaListHelper(ownsSceneFocus).refilling(current::get, owner,
                    "Test owner no longer owns the test list", () -> {
                        ListView<String> replacement = new ListView<>();
                        replacement.setFocusTraversable(true);
                        return replacement;
                    }, replacement -> {
                        current.set(replacement);
                        adopted.add(replacement);
                        itemsSeenOnAdopt.add(replacement.getItems().size());
                    });
        }
    }
}
