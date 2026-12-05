package com.asdasfa.jbs2bg.storage;

/**
 * Caller-facing cancellation, progress, and commit-linearization callbacks for transactional publication.
 */
public interface PublicationHooks {
    /**
     * Returns hooks for non-cancellable publication that always permits commit and discards progress notifications.
     *
     * @return non-cancellable publication hooks
     */
    static PublicationHooks nonCancellable() {
        return new PublicationHooks() {
            @Override
            public void checkCancellation() {
                // Non-cancellable publication intentionally has no cancellation source.
            }

            @Override
            public void beginStaging(long totalFiles) {
                // Non-cancellable publication intentionally discards phase changes.
            }

            @Override
            public void reportStaged(long completedFiles, long totalFiles) {
                // Non-cancellable publication intentionally discards progress.
            }

            @Override
            public boolean beginCommit() {
                return true;
            }
        };
    }

    /** Throws when cancellation has been accepted at the current pre-commit safe point. */
    void checkCancellation();

    /**
     * Announces the cancellable staging phase before the first file byte is written.
     *
     * @param totalFiles total number of files in the batch
     */
    void beginStaging(long totalFiles);

    /**
     * Reports one staged file out of the immutable batch total.
     *
     * @param completedFiles number of files staged so far
     * @param totalFiles     total number of files in the batch
     */
    void reportStaged(long completedFiles, long totalFiles);

    /**
     * Requests admission into the non-cancellable transactional replacement phase.
     *
     * @return true when non-cancellable replacement may begin; false to cancel before touching live destinations
     */
    boolean beginCommit();
}
