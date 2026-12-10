package rikka.shizuku.server

/** Whether an app may use the server right now. The server itself and the manager are never asked. */
public enum class Access {
    Open,

    /** The user paused every app's access; their grants are kept for when it resumes. */
    Paused,

    /** The app runs in an Android user or profile the server does not serve. */
    UserBlocked,
}
