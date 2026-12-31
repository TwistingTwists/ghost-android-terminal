package dev.local.ghostterm.link.transport

internal enum class LinkOp(val wire: String, val transfers: Boolean = false) {
    Open("open"),
    Close("close"),
    Network("network"),
    Resume("resume"),
    Suspend("suspend"),
    Recovery("recovery"),
    Device("device"),
    Host("host"),
    ValidateCode("validate-code"),
    ClaimCode("claim-code"),
    Pair("pair"),
    Discover("discover"),
    Create("create"),
    Attach("attach"),
    Terminate("terminate"),
    Preview("preview"),
    Exec("exec"),
    Upload("upload", true),
    FileInspect("file-inspect"),
    FileList("file-list"),
    FileListAll("file-list-all"),
    FilePut("file-put", true),
    FileGet("file-get", true),
    FileImage("file-image", true),
    FileCancel("file-cancel"),
    FileDecline("file-decline"),
    FileWatch("file-watch"),
    FileWatchAll("file-watch-all"),
}

internal object LinkNative {
    init { System.loadLibrary("ghost_android") }

    fun invoke(
        secret: ByteArray, ticket: String, operation: LinkOp, argument: String,
        data: Int, control: Int, scope: Long = 0,
    ) = call(secret, ticket, operation.wire, argument, data, control, scope)

    private external fun call(
        secret: ByteArray, ticket: String, operation: String, argument: String,
        data: Int, control: Int, scope: Long,
    ): String
}
