package com.asdasfa.jbs2bg.workbench.output;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.asdasfa.jbs2bg.data.Settings;
import com.asdasfa.jbs2bg.data.SettingsTestSupport;
import com.asdasfa.jbs2bg.presentation.OutputArtifact;
import com.asdasfa.jbs2bg.presentation.OutputArtifactPublisherTest;
import com.asdasfa.jbs2bg.project.CustomMorphTargetEdits;
import com.asdasfa.jbs2bg.project.ProjectSession;
import com.asdasfa.jbs2bg.project.SliderChoiceSnapshot;
import com.asdasfa.jbs2bg.project.SliderPresetEdits;
import com.asdasfa.jbs2bg.testing.ManualExecutor;
import com.asdasfa.jbs2bg.workbench.WorkbenchProjectFlow;
import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;

class OutputFeatureTest {

    @TempDir
    java.nio.file.Path temporaryDirectory;

    /** Creates a deterministic central coordinator whose publication lane is the calling test thread. */
    private static JobCoordinator coordinator(ManualExecutor worker) {
        return new JobCoordinator(worker, Runnable::run,
                Clock.fixed(Instant.parse("2026-08-31T18:00:00Z"), ZoneOffset.UTC),
                (delay, action) -> () -> {
                    // These tests settle generation before prolonged-cancellation feedback is relevant.
                }, failure -> {
            throw new AssertionError("Unexpected coordinator callback failure", failure);
        });
    }

    /**
     * Generate captures one Project and Settings basis, then publishes all three output families only after the
     * central worker completes.
     */
    @Test
    void generatePublishesAllArtifactsFromOneCapturedBasis() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of("Waist", Float.valueOf(2f)), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        List<JobCoordinator.Frame> jobFrames = new java.util.ArrayList<>();
        jobs.observe(jobFrames::add);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Captured"));
        projectFlow.apply(SliderPresetEdits.setSliderChoice("Captured",
                new SliderChoiceSnapshot("Waist", true, Integer.valueOf(25), Integer.valueOf(75),
                        25, 75, 0, 100, false)));
        Settings.Snapshot capturedSettings = settings.snapshot();
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(capturedSettings, false)));
        assertEquals(0L, feature.frame().publishedGeneration());

        OutputFeature.Update admitted = feature.dispatch(new OutputFeature.Generate());

        assertTrue(admitted.accepted());
        assertTrue(jobs.frame().active());
        assertEquals("Generate Output", jobs.frame().attempt().orElseThrow().operation().name());
        assertFalse(feature.frame().generatedOutput().isPresent());
        assertEquals(0L, feature.frame().publishedGeneration());

        worker.runNext();

        OutputFeature.Frame completed = feature.frame();
        assertEquals(OutputFeature.Freshness.FRESH, completed.freshness());
        assertEquals(1L, completed.publishedGeneration());
        assertEquals(projectFlow.frame().snapshot(), completed.basis().orElseThrow().projectSnapshot());
        assertEquals(capturedSettings, completed.basis().orElseThrow().settings());
        assertEquals("Captured=Waist@0.5:1.5",
                completed.generatedOutput().orElseThrow().getTemplatesText());
        assertEquals("", completed.generatedOutput().orElseThrow().getMorphsText());
        assertEquals(List.of("Captured"), completed.generatedOutput().orElseThrow().getBosJsonArtifacts().stream()
                .map(artifact -> artifact.getSliderPresetName()).toList());
        assertTrue(feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON)).accepted());
        assertEquals(OutputFeature.Tab.BOS_JSON, feature.frame().selectedTab());
        assertEquals(1L, feature.frame().publishedGeneration());
        assertEquals(List.of("Captured"), feature.frame().bosArtifactNames());
        assertEquals("Captured", feature.frame().selectedBosArtifact().orElseThrow());
        assertEquals(completed.generatedOutput().orElseThrow().getBosJsonArtifacts().getFirst().getText(),
                feature.frame().displayedText());
        assertEquals(JobCoordinator.Lifecycle.COMPLETED,
                jobs.frame().attempt().orElseThrow().lifecycle());
        assertEquals(List.of("Generated Output published"),
                jobs.frame().attempt().orElseThrow().effectsCommitted());
        assertTrue(jobFrames.stream().flatMap(jobFrame -> jobFrame.attempt().stream())
                .anyMatch(attempt -> attempt.progress().completedUnits().isPresent()
                        && attempt.progress().phase().equals("Generating Project output")));
    }

    /** Frame rejects negative, non-strictly-bounded, or zero-on-FRESH published generations while retaining prior generations across EMPTY and INVALIDATED frames. */
    @Test
    void frameEnforcesPublishedGenerationInvariants() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        OutputFeature.Frame fresh = feature.frame();

        assertThrows(IllegalArgumentException.class, () -> new OutputFeature.Frame(
                1L, -1L, Optional.empty(), Optional.empty(),
                OutputFeature.Freshness.EMPTY, OutputFeature.Tab.TEMPLATES, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new OutputFeature.Frame(
                1L, 1L, Optional.empty(), Optional.empty(),
                OutputFeature.Freshness.EMPTY, OutputFeature.Tab.TEMPLATES, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new OutputFeature.Frame(
                2L, 3L, Optional.empty(), Optional.empty(),
                OutputFeature.Freshness.EMPTY, OutputFeature.Tab.TEMPLATES, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new OutputFeature.Frame(
                2L, 0L, fresh.generatedOutput(), fresh.basis(),
                OutputFeature.Freshness.FRESH, OutputFeature.Tab.TEMPLATES, fresh.selectedBosArtifact()));

        OutputFeature.Frame resetAfterPublish = new OutputFeature.Frame(
                3L, 1L, Optional.empty(), Optional.empty(),
                OutputFeature.Freshness.EMPTY, OutputFeature.Tab.TEMPLATES, Optional.empty());
        assertEquals(1L, resetAfterPublish.publishedGeneration());

        OutputFeature.Frame invalidatedAfterPublish = new OutputFeature.Frame(
                3L, 1L, Optional.empty(), Optional.empty(),
                OutputFeature.Freshness.INVALIDATED, OutputFeature.Tab.TEMPLATES, Optional.empty());
        assertEquals(1L, invalidatedAfterPublish.publishedGeneration());
    }

    /**
     * Save-only, unchanged, and rejected Project publications retain accepted Output, while the first content
     * version change invalidates it immediately.
     */
    @Test
    void projectContentVersionAloneControlsAcceptedOutputInvalidation() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Stable"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());

        WorkbenchProjectFlow.Effect chooser = projectFlow.request(WorkbenchProjectFlow.Intent.SAVE_AS)
                .effect().orElseThrow();
        projectFlow.respond(chooser.token(), WorkbenchProjectFlow.Response.selected(
                temporaryDirectory.resolve("stable.jbs2bg")));
        worker.runNext();
        feature.acceptProjectFrame(projectFlow.frame());
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());

        projectFlow.apply(SliderPresetEdits.setUunp("Stable", false));
        feature.acceptProjectFrame(projectFlow.frame());
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());

        projectFlow.apply(SliderPresetEdits.delete("Missing"));
        feature.acceptProjectFrame(projectFlow.frame());
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());

        projectFlow.apply(SliderPresetEdits.create("Changed"));
        feature.acceptProjectFrame(projectFlow.frame());
        assertEquals(OutputFeature.Freshness.INVALIDATED, feature.frame().freshness());
        assertEquals(1L, feature.frame().publishedGeneration());
        assertTrue(feature.frame().generatedOutput().isEmpty());
    }

    /** New/Open lifecycle reset clears Output even when the replacement Project has an equal content version. */
    @Test
    void lifecycleResetClearsOutputIndependentlyOfContentVersion() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.MORPHS));
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());
        assertEquals(1L, feature.frame().publishedGeneration());

        WorkbenchProjectFlow.Update reset = projectFlow.request(WorkbenchProjectFlow.Intent.NEW);
        feature.acceptProjectFrame(reset.frame(), true);

        assertEquals(OutputFeature.Freshness.EMPTY, feature.frame().freshness());
        assertEquals(1L, feature.frame().publishedGeneration());
        assertTrue(feature.frame().generatedOutput().isEmpty());
        assertEquals(OutputFeature.Tab.TEMPLATES, feature.frame().selectedTab());

        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        worker.runNext();
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());
        assertEquals(2L, feature.frame().publishedGeneration());
    }

    /** A Project edit may continue during snapshot-derived Generate and prevents that stale completion publishing. */
    @Test
    void projectEditDuringGenerateProducesStaleActivityWithoutPublishing() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Captured"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));

        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        projectFlow.apply(SliderPresetEdits.create("Newer"));
        feature.acceptProjectFrame(projectFlow.frame());
        worker.runNext();

        assertTrue(feature.frame().generatedOutput().isEmpty());
        assertEquals(0L, feature.frame().publishedGeneration());
        JobCoordinator.Attempt stale = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED_WITH_ISSUES, stale.lifecycle());
        assertEquals("Project changed—Generate again.", stale.summary());
        assertEquals(List.of("STALE_RESULT"), stale.diagnostics().stream()
                .map(JobCoordinator.Diagnostic::code).toList());
    }

    /** Accepted cancellation before generation starts publishes neither artifacts nor a new generation counter. */
    @Test
    void cancelledGenerateNeverPublishesOutput() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));

        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        assertEquals(JobCoordinator.CancelResponse.ACCEPTED, jobs.requestCancel());
        worker.runNext();

        assertEquals(JobCoordinator.Lifecycle.CANCELLED,
                jobs.frame().attempt().orElseThrow().lifecycle());
        assertTrue(feature.frame().generatedOutput().isEmpty());
        assertEquals(0L, feature.frame().publishedGeneration());
    }

    /** Settings or command-option changes invalidate accepted Output and stale an in-flight captured basis. */
    @Test
    void generationSettingsChangesInvalidateAndStaleOutput() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of("Waist", Float.valueOf(2f)), List.of());
        AtomicReference<Optional<OutputFeature.GenerationSettings>> currentSettings = new AtomicReference<>(
                Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Settings basis"));
        OutputFeature feature = new OutputFeature(projectFlow, currentSettings::get);
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());
        assertEquals(1L, feature.frame().publishedGeneration());

        currentSettings.set(Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), true)));
        feature.refreshGenerationSettings();
        assertEquals(OutputFeature.Freshness.INVALIDATED, feature.frame().freshness());
        assertEquals(1L, feature.frame().publishedGeneration());

        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        currentSettings.set(Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        worker.runNext();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED_WITH_ISSUES,
                jobs.frame().attempt().orElseThrow().lifecycle());
        assertEquals(List.of("STALE_RESULT"), jobs.frame().attempt().orElseThrow().diagnostics().stream()
                .map(JobCoordinator.Diagnostic::code).toList());
        assertTrue(feature.frame().generatedOutput().isEmpty());
        assertEquals(1L, feature.frame().publishedGeneration());
    }

    /** Generate refuses immediately without admitting a job when live Settings are unavailable, and rejects null sources. */
    @Test
    void generateRefusesWithoutAdmittingJobWhenLiveSettingsAreUnavailable() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        AtomicReference<Optional<OutputFeature.GenerationSettings>> currentSettings =
                new AtomicReference<>(Optional.empty());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Gated"));
        OutputFeature feature = new OutputFeature(projectFlow, currentSettings::get);
        long initialRevision = feature.frame().revision();

        OutputFeature.Update refused = feature.dispatch(new OutputFeature.Generate());

        assertFalse(refused.accepted());
        assertTrue(refused.effect().isEmpty());
        assertEquals(initialRevision, feature.frame().revision());
        assertEquals(0L, feature.frame().publishedGeneration());
        assertFalse(jobs.frame().active());
        assertTrue(jobs.frame().attempt().isEmpty());

        currentSettings.set(null);
        assertThrows(NullPointerException.class, () -> feature.dispatch(new OutputFeature.Generate()));
        assertFalse(jobs.frame().active());
        assertTrue(jobs.frame().attempt().isEmpty());

        currentSettings.set(Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        worker.runNext();
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());
        assertEquals(1L, feature.frame().publishedGeneration());
    }

    /** Losing live Settings invalidates accepted Output and settles any in-flight Generate as stale. */
    @Test
    void unavailableLiveSettingsInvalidateFreshOutputAndStaleInFlightGenerate() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        OutputFeature.GenerationSettings live = new OutputFeature.GenerationSettings(settings.snapshot(), false);
        AtomicReference<Optional<OutputFeature.GenerationSettings>> currentSettings =
                new AtomicReference<>(Optional.of(live));
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("LiveThenLost"));
        OutputFeature feature = new OutputFeature(projectFlow, currentSettings::get);

        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        worker.runNext();
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());
        assertEquals(1L, feature.frame().publishedGeneration());

        currentSettings.set(Optional.empty());
        assertTrue(feature.refreshGenerationSettings().accepted());
        assertEquals(OutputFeature.Freshness.INVALIDATED, feature.frame().freshness());
        assertTrue(feature.frame().generatedOutput().isEmpty());
        assertEquals(1L, feature.frame().publishedGeneration());

        long invalidatedRevision = feature.frame().revision();
        assertTrue(feature.refreshGenerationSettings().accepted());
        assertEquals(invalidatedRevision, feature.frame().revision());

        currentSettings.set(Optional.of(live));
        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        currentSettings.set(Optional.empty());
        worker.runNext();

        JobCoordinator.Attempt stale = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED_WITH_ISSUES, stale.lifecycle());
        assertEquals(List.of("STALE_RESULT"), stale.diagnostics().stream()
                .map(JobCoordinator.Diagnostic::code).toList());
        assertTrue(stale.effectsCommitted().isEmpty());
        assertEquals(OutputFeature.Freshness.INVALIDATED, feature.frame().freshness());
        assertTrue(feature.frame().generatedOutput().isEmpty());
        assertEquals(1L, feature.frame().publishedGeneration());
    }

    /** BoS selection uses Slider Preset identity and survives tab changes without index-based retargeting. */
    @Test
    void bosArtifactSelectionIsFeatureOwnedAndIdentityStable() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();

        assertTrue(feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON)).accepted());
        assertTrue(feature.dispatch(new OutputFeature.SelectBosArtifact("Beta")).accepted());
        assertEquals(1L, feature.frame().publishedGeneration());
        String betaText = feature.frame().displayedText();
        assertEquals(feature.frame().generatedOutput().orElseThrow().getBosJsonArtifacts().get(1).getText(), betaText);
        assertFalse(feature.dispatch(new OutputFeature.SelectBosArtifact("Missing")).accepted());
        assertEquals("Beta", feature.frame().selectedBosArtifact().orElseThrow());
        assertEquals(betaText, feature.frame().displayedText());
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.TEMPLATES));
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON));
        assertEquals("Beta", feature.frame().selectedBosArtifact().orElseThrow());
        assertEquals(1L, feature.frame().publishedGeneration());
    }

    /** A linked retry recaptures the repaired Project instead of replaying the failed Generate basis. */
    @Test
    void retryRecapturesCurrentProjectAndSettingsBasis() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        String malformedName = "Broken\uD800";
        projectFlow.apply(SliderPresetEdits.create(malformedName));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        JobCoordinator.Attempt failed = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.FAILED, failed.lifecycle());
        assertEquals(0L, feature.frame().publishedGeneration());
        assertTrue(failed.retryAvailable());

        projectFlow.apply(SliderPresetEdits.rename(malformedName, "Repaired"));
        feature.acceptProjectFrame(projectFlow.frame());
        assertTrue(jobs.retry(failed.id()).admitted());
        worker.runNext();

        JobCoordinator.Attempt retried = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED, retried.lifecycle());
        assertEquals(failed.id(), retried.retryOf().orElseThrow());
        assertEquals(1L, feature.frame().publishedGeneration());
        assertEquals("Repaired", feature.frame().generatedOutput().orElseThrow()
                .getBosJsonArtifacts().getFirst().getSliderPresetName());
    }

    /** Generate retry reports a clear unavailable reason while live Settings are absent and succeeds once restored. */
    @Test
    void generateRetryRefusesWithReasonWhileLiveSettingsAreUnavailable() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        OutputFeature.GenerationSettings live = new OutputFeature.GenerationSettings(settings.snapshot(), false);
        AtomicReference<Optional<OutputFeature.GenerationSettings>> currentSettings =
                new AtomicReference<>(Optional.of(live));
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        String malformedName = "Broken\uD800";
        projectFlow.apply(SliderPresetEdits.create(malformedName));
        OutputFeature feature = new OutputFeature(projectFlow, currentSettings::get);

        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        worker.runNext();
        JobCoordinator.Attempt failed = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.FAILED, failed.lifecycle());
        assertTrue(failed.retryAvailable());

        projectFlow.apply(SliderPresetEdits.rename(malformedName, "Repaired"));
        feature.acceptProjectFrame(projectFlow.frame());
        currentSettings.set(Optional.empty());

        JobCoordinator.Admission refused = jobs.retry(failed.id());

        assertFalse(refused.admitted());
        assertEquals(Optional.of("Live Settings are unavailable; save or reload Settings before generating."),
                refused.activeOperation());
        assertFalse(jobs.frame().active());
        assertEquals(failed.id(), jobs.frame().attempt().orElseThrow().id());
        assertEquals(0L, feature.frame().publishedGeneration());

        currentSettings.set(Optional.of(live));
        JobCoordinator.Admission admitted = jobs.retry(failed.id());

        assertTrue(admitted.admitted());
        worker.runNext();
        JobCoordinator.Attempt retried = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED, retried.lifecycle());
        assertEquals(failed.id(), retried.retryOf().orElseThrow());
        assertEquals(1L, feature.frame().publishedGeneration());
        assertEquals("Repaired", feature.frame().generatedOutput().orElseThrow()
                .getBosJsonArtifacts().getFirst().getSliderPresetName());
    }

    /** Copy captures the selected accepted artifact text instead of reading mutable JavaFX control state. */
    @Test
    void copyUsesTheSameAcceptedArtifactDisplayedByTheSelectedOutputTab() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Copied"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON));

        OutputFeature.Update update = feature.dispatch(new OutputFeature.Copy());

        assertTrue(update.accepted());
        OutputFeature.CopyToClipboard effect = assertInstanceOf(OutputFeature.CopyToClipboard.class,
                update.effect().orElseThrow());
        OutputArtifact displayed = update.frame().displayedArtifact().orElseThrow();
        assertEquals(displayed.getFileName(), effect.artifactName());
        assertEquals(displayed.getText(), effect.text());
        assertEquals(update.frame().displayedText(), effect.text());
    }

    /** Export captures accepted displayed bytes and remains truthful when the Project changes before publication. */
    @Test
    void exportPublishesTheCapturedAcceptedBatchThroughTheCentralJobPath() throws Exception {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        List<JobCoordinator.Frame> jobFrames = new java.util.ArrayList<>();
        jobs.observe(jobFrames::add);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Captured export"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        List<OutputArtifact> accepted = feature.frame().generatedOutput().orElseThrow().getArtifacts();

        OutputFeature.ChooseExportDirectory chooser = assertInstanceOf(OutputFeature.ChooseExportDirectory.class,
                feature.dispatch(new OutputFeature.Export()).effect().orElseThrow());
        assertTrue(feature.completeExport(chooser.token(), Optional.of(temporaryDirectory)).accepted());
        projectFlow.apply(SliderPresetEdits.create("Later edit"));
        feature.acceptProjectFrame(projectFlow.frame());
        assertEquals(OutputFeature.Freshness.INVALIDATED, feature.frame().freshness());

        worker.runNext();

        for (OutputArtifact artifact : accepted)
            assertArrayEquals(artifact.getBytes(), Files.readAllBytes(temporaryDirectory.resolve(
                    artifact.getFileName())));
        JobCoordinator.Attempt attempt = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED, attempt.lifecycle());
        assertEquals(List.of(temporaryDirectory.toAbsolutePath().normalize().toString()),
                attempt.operation().destinationLabels());
        assertEquals(List.of("templates.ini", "morphs.ini",
                "Captured export -> Captured export.json"), attempt.operation().sourceLabels());
        assertTrue(attempt.operation().capturedBasis().orElseThrow().contains("Project content version"));
        assertEquals(List.of("Published " + accepted.size() + " Output artifacts"), attempt.effectsCommitted());
        assertTrue(jobFrames.stream().flatMap(frame -> frame.attempt().stream())
                .anyMatch(frame -> frame.progress().phase().equals("Preflighting Output destinations")));
        assertTrue(jobFrames.stream().flatMap(frame -> frame.attempt().stream())
                .anyMatch(frame -> frame.progress().phase().equals("Staging Output artifacts")));
        assertTrue(jobFrames.stream().flatMap(frame -> frame.attempt().stream())
                .anyMatch(frame -> frame.progress().phase().equals("Staging Output artifacts")
                        && frame.progress().completedUnits().orElse(-1L).longValue() == 0L));
        assertTrue(jobFrames.stream().flatMap(frame -> frame.attempt().stream())
                .anyMatch(frame -> frame.lifecycle() == JobCoordinator.Lifecycle.FINISHING
                        && frame.progress().phase().equals("Publishing Output artifacts")));
    }

    /** Export failure retains structured diagnostics and a linked retry that revalidates the destination set. */
    @Test
    void failedExportRetriesTheCurrentAcceptedOutputAfterRepreflight() throws Exception {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Retry export"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        Files.createDirectory(temporaryDirectory.resolve("templates.ini"));
        OutputFeature.ChooseExportDirectory chooser = assertInstanceOf(OutputFeature.ChooseExportDirectory.class,
                feature.dispatch(new OutputFeature.Export()).effect().orElseThrow());
        feature.completeExport(chooser.token(), Optional.of(temporaryDirectory));

        worker.runNext();

        JobCoordinator.Attempt failed = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.FAILED, failed.lifecycle());
        assertEquals(List.of("OUTPUT_EXPORT_FAILED"), failed.diagnostics().stream()
                .map(JobCoordinator.Diagnostic::code).toList());
        assertTrue(failed.retryAvailable());
        Files.delete(temporaryDirectory.resolve("templates.ini"));

        assertTrue(jobs.retry(failed.id()).admitted());
        worker.runNext();

        JobCoordinator.Attempt retried = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED, retried.lifecycle());
        assertEquals(failed.id(), retried.retryOf().orElseThrow());
        assertEquals(feature.frame().generatedOutput().orElseThrow().getTemplatesText(),
                Files.readString(temporaryDirectory.resolve("templates.ini")));
    }

    /** A selected-BoS retry re-resolves the failed attempt's Slider Preset instead of the current UI selection. */
    @Test
    void failedSelectedBosExportRetriesItsOriginalArtifactIdentity() throws Exception {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON));
        feature.dispatch(new OutputFeature.SelectBosArtifact("Alpha"));
        OutputArtifact alpha = feature.frame().displayedArtifact().orElseThrow();
        feature.dispatch(new OutputFeature.SelectBosArtifact("Beta"));
        OutputArtifact beta = feature.frame().displayedArtifact().orElseThrow();
        assertFalse(java.util.Arrays.equals(alpha.getBytes(), beta.getBytes()));
        feature.dispatch(new OutputFeature.SelectBosArtifact("Alpha"));

        Path destination = temporaryDirectory.resolve("original-destination.json");
        Files.createDirectory(destination);
        OutputFeature.ChooseExportFile chooser = assertInstanceOf(OutputFeature.ChooseExportFile.class,
                feature.dispatch(new OutputFeature.ExportSelected()).effect().orElseThrow());
        assertTrue(feature.completeSelectedExport(chooser.token(), Optional.of(destination)).accepted());
        worker.runNext();
        JobCoordinator.Attempt failed = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.FAILED, failed.lifecycle());
        Files.delete(destination);

        assertTrue(feature.dispatch(new OutputFeature.SelectBosArtifact("Beta")).accepted());
        assertTrue(jobs.retry(failed.id()).admitted());
        worker.runNext();

        assertArrayEquals(alpha.getBytes(), Files.readAllBytes(destination));
        JobCoordinator.Attempt retried = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED, retried.lifecycle());
        assertEquals(failed.id(), retried.retryOf().orElseThrow());
        assertEquals(List.of("Alpha -> original-destination.json"), retried.operation().sourceLabels());
    }

    /** A selected-BoS retry requires a new destination after its original Slider Preset identity is renamed. */
    @Test
    void failedSelectedBosExportCannotRetargetAReplacementArtifact() throws Exception {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON));
        feature.dispatch(new OutputFeature.SelectBosArtifact("Alpha"));

        Path destination = temporaryDirectory.resolve("renamed-source.json");
        Files.createDirectory(destination);
        OutputFeature.ChooseExportFile chooser = assertInstanceOf(OutputFeature.ChooseExportFile.class,
                feature.dispatch(new OutputFeature.ExportSelected()).effect().orElseThrow());
        assertTrue(feature.completeSelectedExport(chooser.token(), Optional.of(destination)).accepted());
        worker.runNext();
        JobCoordinator.Attempt failed = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.FAILED, failed.lifecycle());
        Files.delete(destination);

        projectFlow.apply(SliderPresetEdits.rename("Alpha", "Renamed"));
        feature.acceptProjectFrame(projectFlow.frame());
        assertTrue(feature.dispatch(new OutputFeature.Generate()).accepted());
        worker.runNext();
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());

        JobCoordinator.Admission retry = jobs.retry(failed.id());

        assertFalse(retry.admitted());
        assertEquals(Optional.of("The original BoS artifact is no longer available; choose a new destination."),
                retry.activeOperation());
        assertFalse(Files.exists(destination));
    }

    /** Selected BoS export preserves a case-insensitive JSON extension and adds one only when absent. */
    @Test
    void selectedBosExportPublishesOnlyTheDisplayedAcceptedArtifact() throws Exception {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Selected"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON));
        OutputArtifact selected = feature.frame().displayedArtifact().orElseThrow();

        OutputFeature.ChooseExportFile first = assertInstanceOf(OutputFeature.ChooseExportFile.class,
                feature.dispatch(new OutputFeature.ExportSelected()).effect().orElseThrow());
        assertEquals(selected.getFileName(), first.suggestedFileName());
        Path uppercaseExtension = temporaryDirectory.resolve("chosen.JSON");
        assertTrue(feature.completeSelectedExport(first.token(), Optional.of(uppercaseExtension)).accepted());
        worker.runNext();

        assertArrayEquals(selected.getBytes(), Files.readAllBytes(uppercaseExtension));
        assertFalse(Files.exists(temporaryDirectory.resolve("chosen.JSON.json")));
        assertFalse(Files.exists(temporaryDirectory.resolve("templates.ini")));
        assertEquals(List.of("Selected -> chosen.JSON"),
                jobs.frame().attempt().orElseThrow().operation().sourceLabels());

        OutputFeature.ChooseExportFile second = assertInstanceOf(OutputFeature.ChooseExportFile.class,
                feature.dispatch(new OutputFeature.ExportSelected()).effect().orElseThrow());
        Path extensionless = temporaryDirectory.resolve("extensionless");
        assertTrue(feature.completeSelectedExport(second.token(), Optional.of(extensionless)).accepted());
        worker.runNext();

        assertArrayEquals(selected.getBytes(), Files.readAllBytes(temporaryDirectory.resolve("extensionless.json")));
        assertEquals(List.of("Selected -> extensionless.json"),
                jobs.frame().attempt().orElseThrow().operation().sourceLabels());
    }

    /** Unsafe Windows filenames on selected BoS export defer validation to preflight and report OUTPUT_EXPORT_FAILED. */
    @Test
    void selectedBosExportWithUnsafeWindowsFilenameFailsThroughPreflight() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Selected"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON));

        OutputFeature.ChooseExportFile chooser = assertInstanceOf(OutputFeature.ChooseExportFile.class,
                feature.dispatch(new OutputFeature.ExportSelected()).effect().orElseThrow());
        Path unsafeDestination = temporaryDirectory.resolve("CON");
        assertTrue(feature.completeSelectedExport(chooser.token(), Optional.of(unsafeDestination)).accepted());
        worker.runNext();

        JobCoordinator.Attempt failed = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.FAILED, failed.lifecycle());
        assertEquals(List.of("OUTPUT_EXPORT_FAILED"), failed.diagnostics().stream()
                .map(JobCoordinator.Diagnostic::code).toList());
        assertEquals(List.of("Selected -> CON.json"), failed.operation().sourceLabels());
        assertTrue(failed.effectsCommitted().isEmpty());
    }

    /** Pending application shutdown refuses Export and ExportSelected before emitting any native chooser effect. */
    @Test
    void exportAndExportSelectedRefuseWhileShutdownIsRequested() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Shutdown"));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();
        feature.dispatch(new OutputFeature.SelectTab(OutputFeature.Tab.BOS_JSON));
        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());

        assertEquals(JobCoordinator.ShutdownResponse.READY, jobs.requestShutdown());
        assertTrue(jobs.frame().shutdownRequested());
        assertFalse(jobs.frame().active());

        OutputFeature.Update exportDuringShutdown = feature.dispatch(new OutputFeature.Export());
        assertFalse(exportDuringShutdown.accepted());
        assertTrue(exportDuringShutdown.effect().isEmpty());

        OutputFeature.Update selectedDuringShutdown = feature.dispatch(new OutputFeature.ExportSelected());
        assertFalse(selectedDuringShutdown.accepted());
        assertTrue(selectedDuringShutdown.effect().isEmpty());

        assertTrue(jobs.resumeAfterShutdown());
        OutputFeature.Update exportAfterResume = feature.dispatch(new OutputFeature.Export());
        assertTrue(exportAfterResume.accepted());
        assertInstanceOf(OutputFeature.ChooseExportDirectory.class, exportAfterResume.effect().orElseThrow());

        OutputFeature.Update selectedAfterResume = feature.dispatch(new OutputFeature.ExportSelected());
        assertTrue(selectedAfterResume.accepted());
        assertInstanceOf(OutputFeature.ChooseExportFile.class, selectedAfterResume.effect().orElseThrow());
    }

    /** Usable output with unassigned targets publishes with structured warnings instead of a legacy popup. */
    @Test
    void unassignedTargetsPublishAcceptedOutputWithActivityDiagnostics() {
        Settings settings = SettingsTestSupport.installStandardOutput(
                temporaryDirectory.resolve("settings"), Map.of(), List.of());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
        projectFlow.apply(SliderPresetEdits.create("Available"));
        projectFlow.apply(CustomMorphTargetEdits.create("Unassigned", List.of()));
        OutputFeature feature = new OutputFeature(projectFlow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));

        feature.dispatch(new OutputFeature.Generate());
        worker.runNext();

        assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());
        JobCoordinator.Attempt attempt = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED_WITH_ISSUES, attempt.lifecycle());
        assertEquals(List.of("CUSTOM_MORPH_TARGET_WITHOUT_PRESET"), attempt.diagnostics().stream()
                .map(JobCoordinator.Diagnostic::code).toList());
        assertEquals(List.of("Generated Output published"), attempt.effectsCommitted());
    }

    /**
     * Output Export cancellation while another process holds the destination lock cancels promptly on Windows and
     * leaves prior output files untouched.
     */
    @Test
    void exportCanBeCancelledWhileWaitingForTheDirectoryLock() throws Exception {
        Path settingsDirectory = Files.createDirectories(temporaryDirectory.resolve("settings"));
        Path exportDirectory = Files.createDirectories(temporaryDirectory.resolve("export"));
        Path priorTemplates = exportDirectory.resolve("templates.ini");
        Path priorMorphs = exportDirectory.resolve("morphs.ini");
        Files.writeString(priorTemplates, "prior-templates");
        Files.writeString(priorMorphs, "prior-morphs");
        byte[] templatesBefore = Files.readAllBytes(priorTemplates);
        byte[] morphsBefore = Files.readAllBytes(priorMorphs);

        Path ready = temporaryDirectory.resolve("holder.ready");
        Path release = temporaryDirectory.resolve("holder.release");
        String javaName = System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java";
        String javaExecutable = Path.of(System.getProperty("java.home"), "bin", javaName).toString();
        String testClassPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process holder = new ProcessBuilder(javaExecutable, "-cp", testClassPath,
                OutputArtifactPublisherTest.OutputLockHolder.class.getName(), exportDirectory.toString(),
                ready.toString(), release.toString()).redirectErrorStream(true).start();
        Thread exportWorker = null;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.isRegularFile(ready) && holder.isAlive() && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertTrue(Files.isRegularFile(ready), "child process did not acquire the Output lock");

            Settings settings = SettingsTestSupport.installStandardOutput(settingsDirectory, Map.of(), List.of());
            ManualExecutor worker = new ManualExecutor();
            JobCoordinator jobs = coordinator(worker);
            WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow(
                    "BS2BG Preview", ProjectSession.create(settings::snapshot), jobs);
            projectFlow.apply(SliderPresetEdits.create("LockedExport"));
            OutputFeature feature = new OutputFeature(projectFlow,
                    () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
            feature.dispatch(new OutputFeature.Generate());
            worker.runNext();
            assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());

            OutputFeature.ChooseExportDirectory chooser = assertInstanceOf(OutputFeature.ChooseExportDirectory.class,
                    feature.dispatch(new OutputFeature.Export()).effect().orElseThrow());
            assertTrue(feature.completeExport(chooser.token(), Optional.of(exportDirectory)).accepted());

            exportWorker = worker.runNextAsync();
            long workerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean waitingForLock = false;
            while (!waitingForLock && exportWorker.isAlive() && System.nanoTime() < workerDeadline) {
                for (StackTraceElement frame : exportWorker.getStackTrace()) {
                    if (frame.getClassName().equals("com.asdasfa.jbs2bg.storage.TransactionalDirectoryPublisher")
                            && frame.getMethodName().equals("acquire")) {
                        waitingForLock = true;
                        break;
                    }
                }
                if (!waitingForLock)
                    Thread.sleep(10);
            }
            assertTrue(waitingForLock, "Export worker did not reach the blocking Output directory lock");

            AtomicReference<JobCoordinator.CancelResponse> cancelResponse = new AtomicReference<>();
            Thread canceller = new Thread(() -> cancelResponse.set(jobs.requestCancel()),
                    "output-export-canceller");
            canceller.start();
            canceller.join(TimeUnit.SECONDS.toMillis(2));
            boolean promptCancellation = !canceller.isAlive();
            if (!promptCancellation) {
                // Release the child lock so an interrupted Windows file-lock call cannot strand the test process.
                Files.writeString(release, "release");
                canceller.join(TimeUnit.SECONDS.toMillis(5));
            }
            assertTrue(promptCancellation, "requestCancel blocked while another process held the Output lock");
            assertEquals(JobCoordinator.CancelResponse.ACCEPTED, cancelResponse.get());
            exportWorker.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(exportWorker.isAlive(), "cancelled Export remained blocked on the Output directory lock");
            assertTrue(holder.isAlive(), "Export only cancelled after the other process released its lock");
            JobCoordinator.Attempt attempt = jobs.frame().attempt().orElseThrow();
            assertEquals(JobCoordinator.Lifecycle.CANCELLED, attempt.lifecycle());
            assertTrue(attempt.diagnostics().stream().noneMatch(diagnostic ->
                    diagnostic.code().equals("OUTPUT_EXPORT_FAILED")));
            assertTrue(attempt.effectsCommitted().isEmpty());
            assertArrayEquals(templatesBefore, Files.readAllBytes(priorTemplates));
            assertArrayEquals(morphsBefore, Files.readAllBytes(priorMorphs));
            assertFalse(Files.exists(exportDirectory.resolve("LockedExport.json")));
        } finally {
            if (exportWorker != null && exportWorker.isAlive()) {
                exportWorker.interrupt();
                exportWorker.join(TimeUnit.SECONDS.toMillis(5));
            }
            Files.writeString(release, "release");
            if (!holder.waitFor(10, TimeUnit.SECONDS)) {
                holder.destroyForcibly();
                holder.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }
}
