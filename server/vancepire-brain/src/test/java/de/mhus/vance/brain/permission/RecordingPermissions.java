package de.mhus.vance.brain.permission;

import static org.mockito.Mockito.mock;

import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.PermissionDeniedException;
import de.mhus.vance.shared.permission.PermissionService;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.permission.SecurityContext;
import de.mhus.vance.shared.permission.SubjectType;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.mockito.Answers;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

/**
 * A {@link PermissionService} for tests that records every check of a user and
 * answers with the {@link #verdict} the test sets (allow by default). SYSTEM
 * subjects are allowed without being recorded, as in production.
 */
public final class RecordingPermissions {

    public record Check(SecurityContext subject, Resource resource, Action action) {}

    private final List<Check> checks = new CopyOnWriteArrayList<>();
    private volatile boolean verdict = true;
    private final PermissionService service = mock(PermissionService.class, (Answer<Object>) this::answer);

    public PermissionService service() {
        return service;
    }

    public List<Check> checks() {
        return List.copyOf(checks);
    }

    public Check lastCheck() {
        if (checks.isEmpty()) {
            throw new IllegalStateException("No checks recorded");
        }
        return checks.get(checks.size() - 1);
    }

    public RecordingPermissions verdict(boolean verdict) {
        this.verdict = verdict;
        return this;
    }

    private Object answer(InvocationOnMock invocation) throws Throwable {
        String method = invocation.getMethod().getName();
        if (!method.equals("check") && !method.equals("enforce")) {
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        }
        SecurityContext subject = invocation.getArgument(0);
        Resource resource = invocation.getArgument(1);
        Action action = invocation.getArgument(2);
        boolean allowed = true;
        if (subject.subjectType() != SubjectType.SYSTEM) {
            checks.add(new Check(subject, resource, action));
            allowed = verdict;
        }
        if (method.equals("check")) {
            return allowed;
        }
        if (!allowed) {
            throw new PermissionDeniedException(subject, resource, action);
        }
        return null;
    }
}
