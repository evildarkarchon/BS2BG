package com.asdasfa.jbs2bg.filtering;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Application-owned logical model of one filterable, sortable catalog with a
 * single logical selection. It holds the retained view state (column criteria,
 * optional contains-text filter, sort order, selected identity) independently
 * of the rows, so replacing the rows after a Project edit, New, or Open keeps
 * the filter and sort choices and re-resolves the selection by identity.
 * <p>
 * Invariants:
 * <ul>
 * <li>Membership is the AND of every active {@link ColumnCriterion} and any
 * active case-insensitive contains-text filter; sorting never changes
 * membership.</li>
 * <li>Rows are keyed by logical identity; two source rows with the same identity
 * are rejected.</li>
 * <li>The selection is always a member of the visible set. Any change that
 * hides or removes the selected row drops the selection; it is not restored
 * later.</li>
 * <li>{@link #visibleSet()} returns an immutable copy: the scope a bulk command
 * freezes before its one Project edit.</li>
 * <li>Optional timed type-ahead matches prefixes in presentation order against
 * a configured label extractor and resets when rows, filters, or selection
 * clear.</li>
 * </ul>
 * Not thread-safe; intended for single-threaded presentation use.
 *
 * @param <T> row type
 * @param <K> identity type with value equality
 */
public final class FilteredView<T, K> {

    private static final Duration TYPE_AHEAD_TIMEOUT = Duration.ofMillis(750);

    private final Map<String, FilterColumn<T>> columns;
    private final Function<? super T, ? extends K> identity;
    private final Function<? super T, String> searchText;
    private final Clock typeAheadClock;
    private final Function<? super T, String> typeAheadLabel;
    private final Map<String, ColumnCriterion> criteria = new LinkedHashMap<>();
    private String textFilter = "";
    private String normalizedTextFilter = "";
    private List<SortKey> sortOrder;
    private List<T> rows = Collections.emptyList();
    private K selection;
    private String typeAheadPrefix = "";
    private Instant lastTypeAhead;

    /**
     * Creates an empty view.
     *
     * @param columns  the filterable columns, in table order; IDs must be unique
     * @param identity derives the logical identity of a row
     * @throws NullPointerException     when an argument or column is null
     * @throws IllegalArgumentException when two columns share an ID
     */
    public FilteredView(List<FilterColumn<T>> columns, Function<? super T, ? extends K> identity) {
        this(indexColumns(columns), Objects.requireNonNull(identity, "identity"),
                null, Collections.emptyList(), null, null);
    }

    private FilteredView(Map<String, FilterColumn<T>> columns,
                         Function<? super T, ? extends K> identity,
                         Function<? super T, String> searchText,
                         List<SortKey> initialSortOrder,
                         Clock typeAheadClock,
                         Function<? super T, String> typeAheadLabel) {
        this.columns = columns;
        this.identity = identity;
        this.searchText = searchText;
        this.sortOrder = initialSortOrder;
        this.typeAheadClock = typeAheadClock;
        this.typeAheadLabel = typeAheadLabel;
    }

    /**
     * Starts building a view with optional contains-text filtering, initial sort
     * order, and timed type-ahead support.
     *
     * @param columns  the filterable columns, in table order; IDs must be unique
     * @param identity derives the logical identity of a row
     * @param <T>      row type
     * @param <K>      identity type with value equality
     * @return a new builder for a {@link FilteredView}
     * @throws NullPointerException     when an argument or column is null
     * @throws IllegalArgumentException when two columns share an ID
     */
    public static <T, K> Builder<T, K> builder(List<FilterColumn<T>> columns,
                                               Function<? super T, ? extends K> identity) {
        return new Builder<>(columns, identity);
    }

    /**
     * Replaces the source rows, as happens after every rendered Project outcome,
     * New, and Open. Criteria, text filter, and sort order are retained verbatim.
     * The selection is kept only when its identity is still visible under the
     * retained filters; a selection hidden by an active filter is never restored.
     * Callers that must drop the selection regardless (the production New and
     * Open paths do) call {@link #clearSelection()} themselves. Any in-progress
     * type-ahead prefix is reset.
     *
     * @param rows source rows in canonical order
     * @throws NullPointerException     when rows or a row is null
     * @throws IllegalArgumentException when two rows share an identity
     */
    public void setRows(List<? extends T> rows) {
        List<T> copy = new ArrayList<>(Objects.requireNonNull(rows, "rows").size());
        Set<K> seen = new HashSet<>();
        for (T row : rows) {
            Objects.requireNonNull(row, "row");
            K key = identityOf(row);
            if (!seen.add(key))
                throw new IllegalArgumentException("duplicate row identity: " + key);
            copy.add(row);
        }
        this.rows = Collections.unmodifiableList(copy);
        reconcileSelection();
        resetTypeAhead();
    }

    /**
     * @return the canonical source rows, immutable, in source order
     */
    public List<T> getRows() {
        return rows;
    }

    /**
     * Sets the native case-insensitive contains-text filter. The query is not
     * trimmed, so whitespace characters match verbatim; an empty string disables
     * text filtering. Changing the query drops any selection hidden by the new
     * filter and resets type-ahead.
     *
     * @param query raw contains query; empty string disables text filtering
     * @throws NullPointerException  when query is null
     * @throws IllegalStateException when query is non-empty and the view was
     *                               constructed without a {@code searchText}
     *                               extractor
     */
    public void setTextFilter(String query) {
        String next = Objects.requireNonNull(query, "query");
        if (!next.isEmpty() && searchText == null)
            throw new IllegalStateException("text filter requires a searchText extractor");
        this.textFilter = next;
        this.normalizedTextFilter = next.toLowerCase(Locale.ROOT);
        reconcileSelection();
        resetTypeAhead();
    }

    /**
     * @return the current raw contains-text filter, or the empty string when
     * inactive
     */
    public String getTextFilter() {
        return textFilter;
    }

    /**
     * Sets or replaces the criterion for one column. An inactive criterion (one
     * that hides nothing) clears the column instead. Any in-progress type-ahead
     * prefix is reset.
     *
     * @param criterion the criterion to apply
     * @throws NullPointerException     when criterion is null
     * @throws IllegalArgumentException when the column is unknown
     */
    public void setCriterion(ColumnCriterion criterion) {
        String columnId = requireColumn(Objects.requireNonNull(criterion, "criterion").getColumnId());
        if (criterion.isActive())
            criteria.put(columnId, criterion);
        else
            criteria.remove(columnId);
        reconcileSelection();
        resetTypeAhead();
    }

    /**
     * Removes the criterion of one column, if any, and resets type-ahead.
     *
     * @param columnId column to clear
     * @throws NullPointerException     when columnId is null
     * @throws IllegalArgumentException when the column is unknown
     */
    public void clearCriterion(String columnId) {
        criteria.remove(requireColumn(columnId));
        reconcileSelection();
        resetTypeAhead();
    }

    /**
     * Removes every exact column criterion while preserving any active text
     * filter. The selection, if any, stays visible and is kept. Any in-progress
     * type-ahead prefix is reset.
     */
    public void clearAllCriteria() {
        criteria.clear();
        reconcileSelection();
        resetTypeAhead();
    }

    /**
     * @return the active criteria, immutable, in column order
     */
    public List<ColumnCriterion> getCriteria() {
        List<ColumnCriterion> ordered = new ArrayList<>();
        for (String columnId : columns.keySet()) {
            ColumnCriterion criterion = criteria.get(columnId);
            if (criterion != null)
                ordered.add(criterion);
        }
        return Collections.unmodifiableList(ordered);
    }

    /**
     * @return true when at least one column criterion or a non-empty text filter
     * is active
     */
    public boolean isFiltered() {
        return !criteria.isEmpty() || !textFilter.isEmpty();
    }

    /**
     * @return the immutable sort order in priority order
     */
    public List<SortKey> getSortOrder() {
        return sortOrder;
    }

    /**
     * Replaces the sort order. Rows are compared by cell text, key by key; rows
     * that compare equal keep their source order. Membership and selection are
     * unaffected.
     *
     * @param sortOrder sort keys in priority order; empty restores source order
     * @throws NullPointerException     when sortOrder or a key is null
     * @throws IllegalArgumentException when a key names an unknown column
     */
    public void setSortOrder(List<SortKey> sortOrder) {
        this.sortOrder = validateSortOrder(columns, sortOrder);
    }

    /**
     * Selects the row with the given identity if it is currently visible.
     *
     * @param identity logical identity to select
     * @return true when the row is visible and is now selected; false leaves the
     * previous selection untouched
     * @throws NullPointerException when identity is null
     */
    public boolean select(K identity) {
        Objects.requireNonNull(identity, "identity");
        for (T row : rows) {
            K key = identityOf(row);
            if (key.equals(identity) && isVisible(row)) {
                selection = key;
                return true;
            }
        }
        return false;
    }

    /**
     * Clears the logical selection and resets any in-progress type-ahead prefix.
     */
    public void clearSelection() {
        selection = null;
        resetTypeAhead();
    }

    /**
     * @return the selected identity, always a member of the visible set
     */
    public Optional<K> getSelection() {
        return Optional.ofNullable(selection);
    }

    /**
     * @return the currently selected source row snapshot, or empty when
     * unselected
     */
    public Optional<T> selectedRow() {
        if (selection == null)
            return Optional.empty();
        for (T row : rows)
            if (identityOf(row).equals(selection))
                return Optional.of(row);
        return Optional.empty();
    }

    /**
     * Selects a visible row in presentation order using a 750 ms timed prefix.
     * ISO-control and whitespace characters are ignored without changing prefix
     * state or selection. Repeating the same single character within 750 ms
     * cycles through matching rows from after the current selection; extending a
     * multi-character prefix that matches no visible row falls back to matching
     * the newly typed character alone from the start of the visible list.
     *
     * @param character typed character
     * @return true when a visible row matched and is now selected; false leaves
     * the previous selection untouched
     * @throws IllegalStateException when the view was constructed without
     *                               type-ahead configuration
     */
    public boolean typeAhead(char character) {
        if (typeAheadClock == null || typeAheadLabel == null)
            throw new IllegalStateException("type-ahead requires a clock and label extractor");
        if (Character.isISOControl(character) || Character.isWhitespace(character))
            return false;
        String typed = String.valueOf(character).toLowerCase(Locale.ROOT);
        Instant now = typeAheadClock.instant();
        boolean expired = lastTypeAhead == null || now.isBefore(lastTypeAhead)
                || Duration.between(lastTypeAhead, now).compareTo(TYPE_AHEAD_TIMEOUT) > 0;
        boolean repeated = !expired && typeAheadPrefix.length() == 1 && typeAheadPrefix.equals(typed);
        boolean extending = !expired && !repeated && !typeAheadPrefix.isEmpty();
        typeAheadPrefix = extending ? typeAheadPrefix + typed : typed;
        lastTypeAhead = now;

        List<T> visible = visibleSet().getRows();
        if (selectByPrefix(visible, typeAheadPrefix, repeated))
            return true;
        if (extending) {
            typeAheadPrefix = typed;
            return selectByPrefix(visible, typeAheadPrefix, false);
        }
        return false;
    }

    /**
     * Clears any in-progress type-ahead prefix and timestamp so the next typed
     * character starts a fresh prefix.
     */
    public void resetTypeAhead() {
        typeAheadPrefix = "";
        lastTypeAhead = null;
    }

    /**
     * Freezes the current visible set in presentation order.
     *
     * @return an immutable copy that later view changes cannot alter
     */
    public VisibleSet<T, K> visibleSet() {
        List<T> visible = new ArrayList<>();
        for (T row : rows)
            if (isVisible(row))
                visible.add(row);
        sort(visible);
        List<K> identities = new ArrayList<>(visible.size());
        for (T row : visible)
            identities.add(identityOf(row));
        return new VisibleSet<>(visible, identities);
    }

    private boolean isVisible(T row) {
        if (!textFilter.isEmpty()
                && !searchTextOf(row).toLowerCase(Locale.ROOT).contains(normalizedTextFilter))
            return false;
        for (ColumnCriterion criterion : criteria.values())
            if (!criterion.admits(columns.get(criterion.getColumnId()).cellValueOf(row)))
                return false;
        return true;
    }

    /**
     * Stable sort by cell text so equal keys preserve canonical source order, the
     * same guarantee a TableView's sorted items give.
     */
    private void sort(List<T> visible) {
        if (sortOrder.isEmpty())
            return;
        visible.sort((left, right) -> {
            for (SortKey key : sortOrder) {
                FilterColumn<T> column = columns.get(key.getColumnId());
                int comparison = column.cellValueOf(left).compareTo(column.cellValueOf(right));
                if (comparison != 0)
                    return key.getDirection() == SortDirection.DESCENDING ? -comparison : comparison;
            }
            return 0;
        });
    }

    /**
     * Drops the selection when its row is no longer present or no longer visible.
     */
    private void reconcileSelection() {
        if (selection == null)
            return;
        K current = selection;
        selection = null;
        select(current);
    }

    private boolean selectByPrefix(List<T> visible, String prefix, boolean cycle) {
        if (visible.isEmpty())
            return false;
        int start = cycle ? selectedIndex(visible) + 1 : 0;
        for (int offset = 0; offset < visible.size(); offset++) {
            T candidate = visible.get((start + offset) % visible.size());
            if (typeAheadLabelOf(candidate).toLowerCase(Locale.ROOT).startsWith(prefix)) {
                selection = identityOf(candidate);
                return true;
            }
        }
        return false;
    }

    private int selectedIndex(List<T> visible) {
        if (selection == null)
            return -1;
        for (int index = 0; index < visible.size(); index++)
            if (identityOf(visible.get(index)).equals(selection))
                return index;
        return -1;
    }

    private K identityOf(T row) {
        return Objects.requireNonNull(identity.apply(row), "identity of row");
    }

    private String searchTextOf(T row) {
        String value = searchText.apply(row);
        return value == null ? "" : value;
    }

    private String typeAheadLabelOf(T row) {
        String label = typeAheadLabel.apply(row);
        return label == null ? "" : label;
    }

    private String requireColumn(String columnId) {
        if (!columns.containsKey(Objects.requireNonNull(columnId, "columnId")))
            throw new IllegalArgumentException("unknown column: " + columnId);
        return columnId;
    }

    private static <T> Map<String, FilterColumn<T>> indexColumns(List<FilterColumn<T>> columns) {
        Map<String, FilterColumn<T>> byId = new LinkedHashMap<>();
        for (FilterColumn<T> column : Objects.requireNonNull(columns, "columns")) {
            Objects.requireNonNull(column, "column");
            if (byId.put(column.getId(), column) != null)
                throw new IllegalArgumentException("duplicate column id: " + column.getId());
        }
        return Collections.unmodifiableMap(byId);
    }

    private static List<SortKey> validateSortOrder(Map<String, ?> columns, List<SortKey> sortOrder) {
        List<SortKey> copy = new ArrayList<>();
        for (SortKey key : Objects.requireNonNull(sortOrder, "sortOrder"))
            copy.add(Objects.requireNonNull(key, "sort key"));
        for (SortKey key : copy) {
            if (!columns.containsKey(Objects.requireNonNull(key.getColumnId(), "columnId")))
                throw new IllegalArgumentException("unknown column: " + key.getColumnId());
        }
        return Collections.unmodifiableList(copy);
    }

    /**
     * Fluent builder for a {@link FilteredView} with optional contains-text
     * filtering, initial sort order, and timed type-ahead support.
     *
     * @param <T> row type
     * @param <K> identity type with value equality
     */
    public static final class Builder<T, K> {
        private final Map<String, FilterColumn<T>> columns;
        private final Function<? super T, ? extends K> identity;
        private Function<? super T, String> searchText;
        private List<SortKey> initialSortOrder = Collections.emptyList();
        private Clock typeAheadClock;
        private Function<? super T, String> typeAheadLabel;

        private Builder(List<FilterColumn<T>> columns, Function<? super T, ? extends K> identity) {
            this.columns = indexColumns(columns);
            this.identity = Objects.requireNonNull(identity, "identity");
        }

        /**
         * Enables native case-insensitive contains-text filtering against the
         * string derived by {@code searchText}. Null extracted values are
         * normalized to the empty string.
         *
         * @param searchText derives searchable text from a row; may return null
         * @return this builder
         * @throws NullPointerException when searchText is null
         */
        public Builder<T, K> searchText(Function<? super T, String> searchText) {
            this.searchText = Objects.requireNonNull(searchText, "searchText");
            return this;
        }

        /**
         * Sets the initial sort order applied to the built view.
         *
         * @param sortOrder sort keys in priority order; empty restores source order
         * @return this builder
         * @throws NullPointerException     when sortOrder or a key is null
         * @throws IllegalArgumentException when a key names an unknown column
         */
        public Builder<T, K> initialSortOrder(List<SortKey> sortOrder) {
            this.initialSortOrder = validateSortOrder(columns, sortOrder);
            return this;
        }

        /**
         * Enables 750 ms timed prefix type-ahead against the label derived by
         * {@code labelExtractor}. Null extracted labels are normalized to the
         * empty string.
         *
         * @param clock          clock used to measure elapsed time between keys
         * @param labelExtractor derives the type-ahead label of a row; may return null
         * @return this builder
         * @throws NullPointerException when clock or labelExtractor is null
         */
        public Builder<T, K> typeAhead(Clock clock, Function<? super T, String> labelExtractor) {
            this.typeAheadClock = Objects.requireNonNull(clock, "clock");
            this.typeAheadLabel = Objects.requireNonNull(labelExtractor, "labelExtractor");
            return this;
        }

        /**
         * Builds a new empty {@link FilteredView} with the configured options.
         *
         * @return the configured view
         */
        public FilteredView<T, K> build() {
            return new FilteredView<>(columns, identity, searchText, initialSortOrder,
                    typeAheadClock, typeAheadLabel);
        }
    }
}
