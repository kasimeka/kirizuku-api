package kirizuku.log

/**
 * One request the stub app (the package a hidden kirizuku leaves under its old name) passed on to the hidden copy, or
 * could not: one record per request, written as `stub_forward`.
 */
public sealed class StubForward
// The fields every case may set, each case setting its own few.
@Suppress("LongParameterList")
private constructor(
    public val via: StubVia,
    public val action: String?,
    public val outcome: StubOutcome,
    public val target: String? = null,
    error: Throwable? = null,
) : Record {
    internal val error: String? = error?.let(::classOf)

    override val level: Level
        get() = level(outcome.failed)

    public class Forwarded(via: StubVia, action: String?, target: String) :
        StubForward(via, action, FORWARDED, target = target)

    public class NoTarget(via: StubVia, action: String?) : StubForward(via, action, NO_TARGET)

    public class TargetUnreadable(via: StubVia, action: String?, error: Throwable) :
        StubForward(via, action, TARGET_UNREADABLE, error = error)

    public class NotOwnAction(action: String?, target: String) :
        StubForward(AUTOMATION, action, NOT_OWN_ACTION, target = target)

    public class Failed(via: StubVia, action: String?, target: String, error: Throwable) :
        StubForward(via, action, FAILED, target = target, error = error)
}

/** How the request reached the stub, and so how it is passed on. */
public enum class StubVia {
    BINDER_BROADCAST,
    BINDER_ACTIVITY,
    AUTOMATION,
    STATUS,
}

public enum class StubOutcome(public val text: String, public val failed: Boolean) {
    FORWARDED("the stub passed a request on to kirizuku", failed = false),
    NO_TARGET("the stub has no kirizuku to pass a request on to", failed = true),
    TARGET_UNREADABLE("the stub could not read which kirizuku to pass a request on to", failed = true),
    NOT_OWN_ACTION("the stub was sent a request that is not its own", failed = true),
    FAILED("the stub could not pass a request on to kirizuku", failed = true),
}
