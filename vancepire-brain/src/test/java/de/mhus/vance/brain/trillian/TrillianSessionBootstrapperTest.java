package de.mhus.vance.brain.trillian;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.thinkprocess.PromptMode;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.recipe.RecipeSource;
import de.mhus.vance.brain.scheduling.LaneScheduler;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.role.RoleBootstrap;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserDocument;
import de.mhus.vance.shared.user.UserService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Covers the two authority-related contracts of the bootstrap: the minted
 * service-account gets a project-scoped grant, and the headless session is
 * owned by the account's <em>name</em> — {@code SessionDocument.userId} feeds
 * the {@code SecurityContext}, and grants are matched on the name.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TrillianSessionBootstrapperTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "trillian-test";

    @Mock
    UserService userService;

    @Mock
    SessionService sessionService;

    @Mock
    ThinkProcessService thinkProcessService;

    @Mock
    ThinkEngineService thinkEngineService;

    @Mock
    RecipeResolver recipeResolver;

    @Mock
    LaneScheduler laneScheduler;

    @Mock
    ChatMessageService chatMessageService;

    @Mock
    RoleBootstrap roleBootstrap;

    @Mock
    ThinkEngine engine;

    @Mock
    de.mhus.vance.shared.home.HomeBootstrapService homeBootstrapService;

    @Mock
    de.mhus.vance.shared.project.ProjectService projectService;

    @Mock
    TrillianWakeupClaimService claimService;

    @Mock
    TrillianOwnerRequirement ownerRequirement;

    @Mock
    ObjectProvider<de.mhus.vance.brain.project.ProjectLifecycleService> lifecycleProvider;

    @Mock
    de.mhus.vance.brain.project.ProjectLifecycleService lifecycleService;

    @Mock
    TrillianModelGate modelGate;

    @Mock
    TrillianActivationGate activationGate;

    TrillianSessionBootstrapper bootstrapper;

    /** Real registry with the baseline Nature — the seeding path is real logic. */
    private de.mhus.vance.brain.trillian.nature.TrillianNatureRegistry natureRegistry() {
        return new de.mhus.vance.brain.trillian.nature.TrillianNatureRegistry(
                java.util.List.of(new de.mhus.vance.brain.trillian.nature.TrillianNatureVoid(thinkProcessService)));
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        bootstrapper = new TrillianSessionBootstrapper(
                userService,
                sessionService,
                thinkProcessService,
                thinkEngineService,
                recipeResolver,
                laneScheduler,
                chatMessageService,
                natureRegistry(),
                homeBootstrapService,
                projectService,
                claimService,
                ownerRequirement,
                lifecycleProvider,
                modelGate,
                activationGate,
                roleBootstrap);

        when(activationGate.loopsEnabled(anyString(), any(), any())).thenReturn(true);
        when(lifecycleProvider.getObject()).thenReturn(lifecycleService);
        when(claimService.acquireLease(anyString(), any())).thenReturn("lease-token");
        when(userService.existsByTenantAndName(anyString(), anyString())).thenReturn(false);
        de.mhus.vance.shared.project.ProjectDocument home = new de.mhus.vance.shared.project.ProjectDocument();
        home.setName(PROJECT);
        when(homeBootstrapService.ensureHome(anyString(), anyString())).thenReturn(home);
        when(userService.createServiceAccount(anyString(), anyString(), any(), any(), any()))
                .thenAnswer(inv -> {
                    UserDocument user = new UserDocument();
                    user.setName(inv.getArgument(1));
                    user.setId("mongo-object-id");
                    return user;
                });
        when(recipeResolver.applyDefaulting(anyString(), any(), anyString(), anyString(), any()))
                .thenReturn(appliedRecipe());
        when(engine.name()).thenReturn("trillian-user");
        when(engine.version()).thenReturn("1");
        when(thinkEngineService.resolve("trillian-user")).thenReturn(Optional.of(engine));

        SessionDocument userSession = new SessionDocument();
        userSession.setSessionId("sess_user");
        when(sessionService.create(
                        anyString(), anyString(), anyString(), any(), anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(userSession);

        ThinkProcessDocument userProcess = new ThinkProcessDocument();
        userProcess.setId("user-process-id");
        when(thinkProcessService.create(
                        anyString(),
                        any(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyString(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any()))
                .thenReturn(userProcess);

        doAnswer(inv -> {
                    ((Callable<?>) inv.getArgument(1)).call();
                    return CompletableFuture.completedFuture(null);
                })
                .when(laneScheduler)
                .submit(anyString(), any(Callable.class));
    }

    @Test
    void bootstrap_makesTheMintedAccountMemberOfTheControlProject_neverAdmin() {
        // A Trillian works in its human's project, it does not administer it:
        // ADMIN would let it (and a counterpart steering it) rewrite _vance/.
        bootstrap(controlSession(), controlProcess());
        verify(roleBootstrap, never()).grantProjectAdmin(any(), any(), any());

        ArgumentCaptor<String> username = ArgumentCaptor.forClass(String.class);
        verify(roleBootstrap).grantProjectMember(eq(TENANT), eq(PROJECT), username.capture());
        org.assertj.core.api.Assertions.assertThat(username.getValue()).startsWith("_trillian-void-");
    }

    @Test
    void bootstrap_scopesTheGrantToOneProject_neverTheWholeTenant() {
        bootstrap(controlSession(), controlProcess());

        // Cross-project spawning stays denied until someone grants it
        // explicitly — an ephemeral, LLM-driven account must not hold
        // tenant-wide authority.
        verify(roleBootstrap, never()).grantTenantAdmin(any(), any());
    }

    @Test
    void bootstrap_ownsTheUserSessionByAccountName_notMongoId() {
        bootstrap(controlSession(), controlProcess());

        ArgumentCaptor<String> owner = ArgumentCaptor.forClass(String.class);
        verify(sessionService)
                .create(
                        eq(TENANT),
                        owner.capture(),
                        startsWith("_user__trillian-void-"),
                        any(),
                        anyString(),
                        anyString(),
                        any(),
                        eq(true));
        org.assertj.core.api.Assertions.assertThat(owner.getValue())
                .startsWith("_trillian-void-")
                .isNotEqualTo("mongo-object-id");
    }

    @Test
    void bootstrap_grantsTheSameNameItPutsOnTheSession() {
        bootstrap(controlSession(), controlProcess());

        ArgumentCaptor<String> granted = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> owner = ArgumentCaptor.forClass(String.class);
        verify(roleBootstrap).grantProjectMember(any(), any(), granted.capture());
        verify(sessionService).create(any(), owner.capture(), any(), any(), any(), any(), any(), anyBoolean());
        // A mismatch here is invisible at runtime until the first tool call
        // is denied — exactly the failure this pair of fixes removes.
        org.assertj.core.api.Assertions.assertThat(granted.getValue()).isEqualTo(owner.getValue());
    }

    @Test
    void bootstrap_suppressesTheLoopWhenTheActivationGateIsClosed() {
        when(activationGate.loopsEnabled(anyString(), any(), any())).thenReturn(false);

        bootstrap(controlSession(), controlProcess());

        // No account minted, no home ensured, no user session — and the
        // control chat says why once, naming the setting to flip.
        verify(userService, never()).createServiceAccount(anyString(), anyString(), any(), any(), any());
        verify(sessionService, never())
                .create(anyString(), anyString(), anyString(), any(), anyString(), anyString(), any(), anyBoolean());
        ArgumentCaptor<ChatMessageDocument> message = ArgumentCaptor.forClass(ChatMessageDocument.class);
        verify(chatMessageService).append(message.capture());
        org.assertj.core.api.Assertions.assertThat(message.getValue().getContent())
                .contains(TrillianActivationGate.ENABLED_KEY);
    }

    @Test
    void bootstrap_announcesTheWorkerIdentityAsAPersistentChatMessage() {
        bootstrap(controlSession(), controlProcess());

        ArgumentCaptor<ChatMessageDocument> message = ArgumentCaptor.forClass(ChatMessageDocument.class);
        verify(chatMessageService).append(message.capture());
        ArgumentCaptor<String> granted = ArgumentCaptor.forClass(String.class);
        verify(roleBootstrap).grantProjectMember(any(), any(), granted.capture());

        // The operator needs this name to widen the worker's reach later;
        // the brain log is not a place they can be expected to look.
        org.assertj.core.api.Assertions.assertThat(message.getValue().getContent())
                .contains(granted.getValue())
                .contains("_user__trillian-void-");
        org.assertj.core.api.Assertions.assertThat(message.getValue().getSessionId())
                .isEqualTo("sess_control");
    }

    @Test
    void announceFailure_doesNotAbortTheBootstrap() {
        org.mockito.Mockito.when(chatMessageService.append(any())).thenThrow(new IllegalStateException("mongo down"));

        bootstrap(controlSession(), controlProcess());

        // The pair is wired regardless — losing the announcement must not
        // cost the session its worker.
        verify(thinkProcessService, org.mockito.Mockito.atLeastOnce())
                .replaceEngineParams(
                        eq("control-process-id"),
                        org.mockito.ArgumentMatchers.argThat(
                                p -> p.containsKey(TrillianSessionBootstrapper.PARAM_PEER_PROCESS_ID)));
    }

    @Test
    void theAnnouncement_usesTheNaturesCallName() {
        de.mhus.vance.brain.trillian.nature.TrillianNature named =
                new de.mhus.vance.brain.trillian.nature.TrillianNature() {
                    @Override
                    public String id() {
                        return "adam";
                    }

                    @Override
                    public String title() {
                        return "test";
                    }

                    @Override
                    public boolean multiHead() {
                        return false;
                    }

                    @Override
                    public Map<String, Object> initialAttributes(String tenantId, String projectId, String account) {
                        return Map.of("name", "Ada");
                    }

                    @Override
                    public String callName(Map<String, Object> attributes) {
                        return "Ada";
                    }
                };
        bootstrapper = new TrillianSessionBootstrapper(
                userService,
                sessionService,
                thinkProcessService,
                thinkEngineService,
                recipeResolver,
                laneScheduler,
                chatMessageService,
                new de.mhus.vance.brain.trillian.nature.TrillianNatureRegistry(java.util.List.of(named)),
                homeBootstrapService,
                projectService,
                claimService,
                ownerRequirement,
                lifecycleProvider,
                modelGate,
                activationGate,
                roleBootstrap);

        bootstrap(controlSession(), controlProcess("adam"));

        ArgumentCaptor<de.mhus.vance.shared.chat.ChatMessageDocument> message =
                ArgumentCaptor.forClass(de.mhus.vance.shared.chat.ChatMessageDocument.class);
        verify(chatMessageService).append(message.capture());
        // The human meets a name, not a class — and the account is still
        // there, because that is what they need in order to grant access.
        org.assertj.core.api.Assertions.assertThat(message.getValue().getContent())
                .startsWith("I am Ada")
                .contains("_trillian-adam-");
    }

    @Test
    void aHubAsControlProject_getsATrillianWhoseLoopLivesInItsOwnHome() {
        // The control session may sit in a human's hub; the loop session
        // still lives in the account's own home, not in the control project.
        SessionDocument session = controlSession();
        session.setProjectId("_user_marvin");

        bootstrap(session, controlProcess());

        verify(userService).createServiceAccount(anyString(), anyString(), any(), any(), any());
        verify(sessionService)
                .create(
                        eq(TENANT),
                        anyString(),
                        startsWith("_user__trillian-"),
                        any(),
                        anyString(),
                        anyString(),
                        any(),
                        eq(true));
    }

    @Test
    void bootstrap_bringsTheHomeAndMarksItAsNeedingToRun() {
        // A live loop is waiting work: its hub must be started again after a restart,
        // or no heartbeat ever wakes it.
        bootstrap(controlSession(), controlProcess());

        verify(ownerRequirement).recompute(eq(TENANT), startsWith("_user__trillian-"));
        verify(lifecycleService).bring(eq(TENANT), startsWith("_user__trillian-"));
    }

    @Test
    void workerRecipe_isDerivedFromTheNature() {
        bootstrap(controlSession(), controlProcess("a"));

        // The loop's prompt reads this instead of naming a recipe in
        // prose, so a new Nature brings its own worker without forking
        // the prompt.
        ArgumentCaptor<Map<String, Object>> params = paramsCaptor();
        verify(thinkProcessService)
                .create(
                        anyString(),
                        any(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyString(),
                        any(),
                        any(),
                        any(),
                        params.capture(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any());
        org.assertj.core.api.Assertions.assertThat(params.getValue())
                .containsEntry(TrillianSessionBootstrapper.PARAM_WORKER_RECIPE, "trillian-worker-a");
    }

    @Test
    void workerRecipe_defaultsToTheVoidNature() {
        bootstrap(controlSession(), controlProcess());

        ArgumentCaptor<Map<String, Object>> params = paramsCaptor();
        verify(thinkProcessService)
                .create(
                        anyString(),
                        any(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyString(),
                        any(),
                        any(),
                        any(),
                        params.capture(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any());
        org.assertj.core.api.Assertions.assertThat(params.getValue())
                .containsEntry(TrillianSessionBootstrapper.PARAM_WORKER_RECIPE, "trillian-worker-void");
    }

    @Test
    void theAccountName_carriesTheNatureAsItsOwnPart() {
        bootstrap(controlSession(), controlProcess("alpha"));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(userService).createServiceAccount(anyString(), name.capture(), any(), any(), any());

        // Three parts, so a Nature id may be a word rather than a letter,
        // and so the id can be read back out of the name at all — with
        // _trillian-a1535 that required knowing where the id ends.
        org.assertj.core.api.Assertions.assertThat(name.getValue()).matches("_trillian-alpha-\\d{4}");
    }

    @Test
    void theAccountName_staysAServiceAccount() {
        bootstrap(controlSession(), controlProcess("alpha"));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(userService).createServiceAccount(anyString(), name.capture(), any(), any(), any());

        // The leading underscore is the tenant-wide marker for accounts
        // nobody logs into; losing it would make the worker look like a
        // person in every user list.
        org.assertj.core.api.Assertions.assertThat(name.getValue()).startsWith("_");
    }

    @Test
    void theTitle_isSeededButNotTheIdentity() {
        bootstrap(controlSession(), controlProcess("alpha"));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        verify(userService).createServiceAccount(anyString(), name.capture(), any(), title.capture(), any());

        // The title is what a human reads and may rename; the account
        // name never changes. Seeding one from the other is a starting
        // value, not a derivation to be recomputed later.
        org.assertj.core.api.Assertions.assertThat(title.getValue())
                .isEqualTo("Trillian " + name.getValue().substring("_trillian-".length()));
    }

    @Test
    void aPersistentNature_seedsTheWorkerFromItsOwnStore() {
        // The carrying dance across an archive only covers a reactivate.
        // A Nature that keeps its attributes somewhere durable has to be
        // asked when there is nothing to carry — otherwise "persistent"
        // means "persistent until the next restart".
        de.mhus.vance.brain.trillian.nature.TrillianNature persistent =
                new de.mhus.vance.brain.trillian.nature.TrillianNature() {
                    @Override
                    public String id() {
                        return "adam";
                    }

                    @Override
                    public String title() {
                        return "test";
                    }

                    @Override
                    public boolean multiHead() {
                        return false;
                    }

                    @Override
                    public Map<String, Object> initialAttributes(String tenantId, String projectId, String account) {
                        return Map.of("persona", "restored from disk");
                    }
                };
        bootstrapper = new TrillianSessionBootstrapper(
                userService,
                sessionService,
                thinkProcessService,
                thinkEngineService,
                recipeResolver,
                laneScheduler,
                chatMessageService,
                new de.mhus.vance.brain.trillian.nature.TrillianNatureRegistry(java.util.List.of(persistent)),
                homeBootstrapService,
                projectService,
                claimService,
                ownerRequirement,
                lifecycleProvider,
                modelGate,
                activationGate,
                roleBootstrap);

        bootstrap(controlSession(), controlProcess("adam"));

        ArgumentCaptor<Map<String, Object>> params = paramsCaptor();
        verify(thinkProcessService)
                .create(
                        anyString(),
                        any(),
                        anyString(),
                        anyString(),
                        anyString(),
                        anyString(),
                        any(),
                        any(),
                        any(),
                        params.capture(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any());
        org.assertj.core.api.Assertions.assertThat(params.getValue())
                .containsEntry(TrillianInternalApi.PARAM_ATTRIBUTES, Map.of("persona", "restored from disk"));
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, Object>> paramsCaptor() {
        return ArgumentCaptor.forClass((Class<Map<String, Object>>) (Class<?>) Map.class);
    }

    @Test
    void aRefusedModel_mintsNothing() {
        // The gate used to run after the mint: every control turn then left
        // another account with project-ADMIN and another hub behind.
        org.mockito.Mockito.doThrow(new IllegalStateException("model 'x:y' is not approved"))
                .when(modelGate)
                .checkLoopModel(anyString(), anyString(), any(), any(), any());

        bootstrap(controlSession(), controlProcess());

        verify(userService, never()).createServiceAccount(anyString(), anyString(), any(), any(), any());
        verify(homeBootstrapService, never()).ensureHome(anyString(), anyString());
        verify(roleBootstrap, never()).grantProjectMember(any(), any(), any());
    }

    @Test
    void anAdoptedAccount_holdsItsOwnPlace_andIsNotChecked() {
        ThinkProcessDocument previous = new ThinkProcessDocument();
        previous.setId("previous-chat");
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put(TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME, "_trillian-void-0001");
        previous.setEngineParams(params);
        when(thinkProcessService.findBySession(TENANT, "sess_control")).thenReturn(List.of(previous));
        when(userService.existsByTenantAndName(TENANT, "_trillian-void-0001")).thenReturn(true);

        bootstrap(controlSession(), controlProcess());

        verify(userService, never()).createServiceAccount(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void aFreshAccount_isMintedThroughTheEnforcingMethod() {
        bootstrap(controlSession(), controlProcess());

        verify(userService).createServiceAccount(eq(TENANT), startsWith("_trillian-void-"), any(), any(), any());
    }

    @Test
    void theModelGate_readsTheControlProjectAsItsProjectLayer() {
        bootstrap(controlSession(), controlProcess());

        // D8: user (hub) -> project -> tenant. The project layer is the
        // project the Trillian was started in; the model itself resolves
        // where the loop will run (the hub).
        verify(modelGate)
                .checkLoopModel(
                        eq(TENANT), startsWith("_trillian-void-"), eq(PROJECT), startsWith("_user__trillian-"), any());
    }

    @Test
    void theMintedName_isRecordedBeforeAnythingElseCanFail() {
        when(homeBootstrapService.ensureHome(anyString(), anyString())).thenThrow(new IllegalStateException("db down"));

        bootstrap(controlSession(), controlProcess());

        // The next attempt adopts this account instead of minting another.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> params = paramsCaptor();
        verify(thinkProcessService).replaceEngineParams(eq("control-process-id"), params.capture());
        org.assertj.core.api.Assertions.assertThat(params.getValue())
                .containsKey(TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME);
    }

    @Test
    void aBootstrapHeldElsewhere_isLeftToItsHolder() {
        when(claimService.acquireLease(anyString(), any())).thenReturn(null);

        bootstrap(controlSession(), controlProcess());

        verify(userService, never()).createServiceAccount(anyString(), anyString(), any(), any(), any());
        verify(sessionService, never())
                .create(anyString(), anyString(), anyString(), any(), anyString(), anyString(), any(), anyBoolean());
    }

    @Test
    void aNameWhoseHubStillExists_isNotHandedOutAgain() {
        // A hub sweep that did not finish leaves rows the next holder of
        // the name would inherit.
        when(projectService.existsByTenantAndName(eq(TENANT), startsWith("_user__trillian-")))
                .thenReturn(true, false);

        bootstrap(controlSession(), controlProcess());

        verify(projectService, org.mockito.Mockito.times(2))
                .existsByTenantAndName(eq(TENANT), startsWith("_user__trillian-"));
    }

    @Test
    void ensureUserLoop_rebuild_carriesTheDepartingLoopsAttributes() {
        // Parking and unwiring used to be two writes from one stale copy —
        // the second erased what the first had parked.
        ThinkProcessDocument control = controlProcess();
        Map<String, Object> wired = new java.util.LinkedHashMap<>();
        wired.put(TrillianSessionBootstrapper.PARAM_PEER_PROCESS_ID, "old-loop");
        wired.put(TrillianSessionBootstrapper.PARAM_PEER_SESSION_ID, "old-session");
        wired.put(TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME, "_trillian-void-0001");
        control.setEngineParams(wired);
        control.setSessionId("sess_control");
        ThinkProcessDocument oldLoop = new ThinkProcessDocument();
        oldLoop.setId("old-loop");
        oldLoop.setStatus(de.mhus.vance.api.thinkprocess.ThinkProcessStatus.CLOSED);
        Map<String, Object> loopParams = new java.util.LinkedHashMap<>();
        loopParams.put(TrillianInternalApi.PARAM_ATTRIBUTES, Map.of("persona", "kept"));
        oldLoop.setEngineParams(loopParams);
        when(thinkProcessService.findById("control-process-id")).thenReturn(Optional.of(control));
        when(thinkProcessService.findById("old-loop")).thenReturn(Optional.of(oldLoop));
        when(sessionService.findBySessionId("sess_control")).thenReturn(Optional.of(controlSession()));

        bootstrapper.ensureUserLoop(control);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> params = paramsCaptor();
        verify(thinkProcessService, org.mockito.Mockito.atLeastOnce())
                .replaceEngineParams(eq("control-process-id"), params.capture());
        Map<String, Object> unwired = params.getAllValues().get(0);
        org.assertj.core.api.Assertions.assertThat(unwired)
                .doesNotContainKey(TrillianSessionBootstrapper.PARAM_PEER_PROCESS_ID)
                .containsEntry(TrillianSessionBootstrapper.PARAM_CARRIED_ATTRIBUTES, Map.of("persona", "kept"));
    }

    @Test
    void ensureUserLoop_whileAnotherCallerBuilds_waitsForTheBuild_insteadOfAnsweringHalfBuilt() {
        // A closed loop session wakes Control, whose turn rebuilds the loop;
        // a second caller used to answer "not alive" from the half-built
        // state. Now it waits for the lease and checks the finished pair.
        ThinkProcessDocument control = controlProcess();
        Map<String, Object> wired = new java.util.LinkedHashMap<>();
        wired.put(TrillianSessionBootstrapper.PARAM_PEER_PROCESS_ID, "new-loop");
        wired.put(TrillianSessionBootstrapper.PARAM_PEER_SESSION_ID, "new-session");
        control.setEngineParams(wired);
        control.setSessionId("sess_control");
        ThinkProcessDocument newLoop = new ThinkProcessDocument();
        newLoop.setId("new-loop");
        newLoop.setStatus(de.mhus.vance.api.thinkprocess.ThinkProcessStatus.IDLE);
        when(thinkProcessService.findById("control-process-id")).thenReturn(Optional.of(control));
        when(thinkProcessService.findById("new-loop")).thenReturn(Optional.of(newLoop));
        when(sessionService.findBySessionId("sess_control")).thenReturn(Optional.of(controlSession()));
        SessionDocument loopSession = new SessionDocument();
        loopSession.setSessionId("new-session");
        loopSession.setStatus(de.mhus.vance.api.session.SessionStatus.IDLE);
        when(sessionService.findBySessionId("new-session")).thenReturn(Optional.of(loopSession));
        when(claimService.acquireLease(anyString(), any())).thenReturn(null, null, "lease-token");

        boolean alive = bootstrapper.ensureUserLoop(control);

        org.assertj.core.api.Assertions.assertThat(alive).isTrue();
        verify(claimService, org.mockito.Mockito.times(3)).acquireLease(anyString(), any());
        verify(claimService).releaseLease(anyString(), eq("lease-token"));
    }

    @Test
    void nonControlProcess_isNotBootstrapped() {
        ThinkProcessDocument arthur = new ThinkProcessDocument();
        arthur.setId("chat");
        arthur.setThinkEngine("arthur");

        bootstrap(controlSession(), arthur);

        verify(roleBootstrap, never()).grantProjectMember(any(), any(), any());
        verify(userService, never()).createServiceAccount(any(), any(), any(), any(), any());
    }

    /**
     * The bootstrap decides on a freshly read process; the read returns the
     * document the test hands in.
     */
    private void bootstrap(SessionDocument session, ThinkProcessDocument control) {
        when(thinkProcessService.findById(control.getId())).thenReturn(Optional.of(control));
        bootstrapper.maybeBootstrap(session, control);
    }

    private static SessionDocument controlSession() {
        SessionDocument session = new SessionDocument();
        session.setSessionId("sess_control");
        session.setTenantId(TENANT);
        session.setProjectId(PROJECT);
        session.setUserId("marvin.acme");
        return session;
    }

    private static ThinkProcessDocument controlProcess() {
        ThinkProcessDocument process = new ThinkProcessDocument();
        process.setId("control-process-id");
        process.setThinkEngine(TrillianSessionBootstrapper.CONTROL_ENGINE_NAME);
        return process;
    }

    /** Control process pinning a specific Nature. */
    private static ThinkProcessDocument controlProcess(String nature) {
        ThinkProcessDocument process = controlProcess();
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put(TrillianSessionBootstrapper.PARAM_NATURE, nature);
        process.setEngineParams(params);
        return process;
    }

    private static AppliedRecipe appliedRecipe() {
        return new AppliedRecipe(
                "trillian-user-void",
                "trillian-user",
                Map.of(),
                null,
                null,
                PromptMode.APPEND,
                null,
                null,
                null,
                List.of(),
                null,
                RecipeSource.RESOURCE,
                List.of(),
                null);
    }
}
