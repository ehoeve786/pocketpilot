package app.pocketpilot.core.tools

import app.pocketpilot.capability.api.apps.AppAdmin
import app.pocketpilot.capability.api.apps.AppAdminArgs
import app.pocketpilot.capability.api.apps.AppPermissions
import app.pocketpilot.core.model.CapabilityId
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.ToolAnnotations
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.model.boolean
import app.pocketpilot.core.model.string
import app.pocketpilot.core.orchestrator.ToolHandler
import kotlinx.serialization.json.JsonObject

internal const val PACKAGE_PROP = """"package":{"type":"string","description":"Package name, for example com.example.app"}"""

internal fun adminSpec(
    name: String,
    title: String,
    description: String,
    properties: String,
    required: String,
    tier: RiskTier,
    readOnly: Boolean = false,
) = ToolSpec(
    name = name,
    title = title,
    description = description,
    inputSchema = schema("""{"type":"object","properties":{$properties},"required":[$required],"additionalProperties":false}"""),
    riskTier = tier,
    requiredScopes = setOf(if (readOnly) Scope.APPS_READ else Scope.APPS_CONTROL),
    requiredCapabilities = setOf(CapabilityId.RUN_SHELL),
    annotations = ToolAnnotations(readOnly = readOnly, destructive = tier == RiskTier.DESTRUCTIVE, idempotent = true),
)

/** The app a call changes, so policy refuses apps on the deny list, such as banking and authenticator apps. */
private fun ToolCall.changedPackage(): String? = arguments.string("package")

internal fun JsonObject.packageName(): String {
    val name = string("package") ?: invalid("Give package, for example com.example.app")
    if (!AppAdminArgs.PACKAGE.matches(name)) invalid("Not a package name: $name")
    return name
}

/** `app.stop`: force-stops an app (spec section 5). */
class AppStopTool(
    private val admin: AppAdmin,
) : ToolHandler {
    override val spec =
        adminSpec(
            "app.stop",
            "Force stop app",
            "Force-stops an app and its background work, like Force stop in App info.",
            PACKAGE_PROP,
            "\"package\"",
            RiskTier.SENSITIVE,
        )

    override suspend fun targetPackage(call: ToolCall): String? = call.changedPackage()

    override suspend fun confirmationDetail(call: ToolCall): String = "Force stop ${call.arguments.string("package")}"

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val pkg = call.arguments.packageName()
        admin.forceStop(pkg)
        return ToolResult.success("Stopped $pkg.")
    }
}

/** `app.permissions`: an app's runtime permissions and app ops. */
class AppPermissionsTool(
    private val admin: AppAdmin,
) : ToolHandler {
    override val spec =
        adminSpec(
            "app.permissions",
            "App permissions",
            "Lists an app's runtime permissions (granted or not) and its app ops that have a mode set, such as RUN_IN_BACKGROUND.",
            PACKAGE_PROP,
            "\"package\"",
            RiskTier.READ,
            readOnly = true,
        )

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult =
        ToolResult.success(compactJson.encodeToString(AppPermissions.serializer(), admin.permissions(call.arguments.packageName())))
}

/** `app.set_permission`: grants or revokes one runtime permission. */
class AppSetPermissionTool(
    private val admin: AppAdmin,
) : ToolHandler {
    override val spec =
        adminSpec(
            "app.set_permission",
            "Grant or revoke permission",
            "Grants or revokes a runtime permission (pm grant/revoke), for example android.permission.CAMERA. " +
                "Only runtime permissions the app requests, as listed by app.permissions, can change.",
            """$PACKAGE_PROP,"permission":{"type":"string"},"granted":{"type":"boolean"}""",
            "\"package\",\"permission\",\"granted\"",
            RiskTier.SENSITIVE,
        )

    override suspend fun targetPackage(call: ToolCall): String? = call.changedPackage()

    override suspend fun confirmationDetail(call: ToolCall): String =
        "${if (call.arguments.boolean("granted") == true) "Grant" else "Revoke"} ${call.arguments.string("permission")} " +
            "for ${call.arguments.string("package")}"

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val pkg = call.arguments.packageName()
        val permission = call.arguments.string("permission") ?: invalid("Give permission")
        if (permission !in AppAdminArgs.RUNTIME_PERMISSIONS) invalid("$permission is not a runtime permission; only those can change")
        val granted = call.arguments.boolean("granted") ?: invalid("Give granted: true or false")
        if (permission !in admin.permissions(pkg).runtime) invalid("$pkg does not request $permission")
        admin.setPermission(pkg, permission, granted)
        return ToolResult.success("${if (granted) "Granted" else "Revoked"} $permission for $pkg.")
    }
}

/** `app.set_appop`: sets one app op mode. */
class AppSetAppOpTool(
    private val admin: AppAdmin,
) : ToolHandler {
    override val spec =
        adminSpec(
            "app.set_appop",
            "Set app op",
            "Sets an app op (appops set), for example RUN_IN_BACKGROUND to ignore to stop background running, " +
                "or CAMERA to allow. Ops such as SYSTEM_ALERT_WINDOW or PROJECT_MEDIA can only be restricted. " +
                "Ops backed by a runtime permission (CAMERA, BLUETOOTH_SCAN, FINE_LOCATION…) follow its grant: " +
                "to change one for good, grant or revoke the permission with app.set_permission. Modes: ${AppAdminArgs.MODES.joinToString()}.",
            """$PACKAGE_PROP,"op":{"type":"string"},"mode":{"type":"string","enum":[${AppAdminArgs.MODES.joinToString(
                ",",
            ) { "\"$it\"" }}]}""",
            "\"package\",\"op\",\"mode\"",
            RiskTier.SENSITIVE,
        )

    override suspend fun targetPackage(call: ToolCall): String? = call.changedPackage()

    override suspend fun confirmationDetail(call: ToolCall): String =
        "Set ${call.arguments.string("op")} to ${call.arguments.string("mode")} for ${call.arguments.string("package")}"

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val pkg = call.arguments.packageName()
        val op = call.arguments.string("op") ?: invalid("Give op")
        val mode = call.arguments.string("mode") ?: invalid("Give mode")
        runCatching { AppAdminArgs.checkOpChange(op, mode) }.onFailure { invalid(it.message ?: "Not allowed: $op $mode") }
        admin.setAppOp(pkg, op, mode)
        return ToolResult.success("Set $op to $mode for $pkg.${permissionHint(pkg, op, mode)}")
    }

    /** Points to the permission when Android will sync [op] back from its grant; empty otherwise. */
    private suspend fun permissionHint(
        pkg: String,
        op: String,
        mode: String,
    ): String {
        if (mode == "default") return ""
        val permission = AppAdminArgs.permissionBehind(op) ?: return ""
        val granted = runCatching { admin.permissions(pkg).runtime[permission] }.getOrNull() ?: return ""
        val opens = AppAdminArgs.opensUp(mode)
        return when {
            opens && !granted -> " Android may put it back while $permission is denied: grant it with app.set_permission."
            !opens && granted -> " Android may put it back while $permission is granted: revoke it with app.set_permission."
            else -> ""
        }
    }
}

/** `app.set_enabled`: disables or re-enables an app. */
class AppSetEnabledTool(
    private val admin: AppAdmin,
) : ToolHandler {
    override val spec =
        adminSpec(
            "app.set_enabled",
            "Disable or enable app",
            "Disables an app for this user (pm disable-user), hiding it and stopping it from running, or enables it again.",
            """$PACKAGE_PROP,"enabled":{"type":"boolean"}""",
            "\"package\",\"enabled\"",
            RiskTier.DESTRUCTIVE,
        )

    override suspend fun targetPackage(call: ToolCall): String? = call.changedPackage()

    override suspend fun confirmationDetail(call: ToolCall): String =
        "${if (call.arguments.boolean("enabled") == true) "Enable" else "Disable"} ${call.arguments.string("package")}"

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val pkg = call.arguments.packageName()
        val enabled = call.arguments.boolean("enabled") ?: invalid("Give enabled: true or false")
        admin.setEnabled(pkg, enabled)
        return ToolResult.success("${if (enabled) "Enabled" else "Disabled"} $pkg.")
    }
}

/** `app.clear_data`: wipes an app's data, like Clear storage. */
class AppClearDataTool(
    private val admin: AppAdmin,
) : ToolHandler {
    override val spec =
        adminSpec(
            "app.clear_data",
            "Clear app data",
            "Deletes all of an app's data, accounts and settings (pm clear), like Clear storage. This cannot be undone.",
            PACKAGE_PROP,
            "\"package\"",
            RiskTier.DESTRUCTIVE,
        )

    override suspend fun targetPackage(call: ToolCall): String? = call.changedPackage()

    override suspend fun confirmationDetail(call: ToolCall): String = "Delete all data of ${call.arguments.string("package")}"

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val pkg = call.arguments.packageName()
        admin.clearData(pkg)
        return ToolResult.success("Cleared all data of $pkg.")
    }
}

/** `app.set_battery_optimization`: lets an app run in Doze, or optimizes it again. */
class AppSetBatteryOptimizationTool(
    private val admin: AppAdmin,
) : ToolHandler {
    override val spec =
        adminSpec(
            "app.set_battery_optimization",
            "Set battery optimization",
            "Turns battery optimization off or on for an app (cmd deviceidle whitelist). Off keeps it running in Doze, " +
                "for example Termux, Tailscale or a messaging app that misses notifications.",
            """$PACKAGE_PROP,"optimized":{"type":"boolean","description":"false lets the app run in the background"}""",
            "\"package\",\"optimized\"",
            RiskTier.SENSITIVE,
        )

    override suspend fun targetPackage(call: ToolCall): String? = call.changedPackage()

    override suspend fun confirmationDetail(call: ToolCall): String =
        "Turn battery optimization ${if (call.arguments.boolean(
                "optimized",
            ) == true
        ) {
            "on"
        } else {
            "off"
        }} for ${call.arguments.string("package")}"

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val pkg = call.arguments.packageName()
        val optimized = call.arguments.boolean("optimized") ?: invalid("Give optimized: true or false")
        admin.setBatteryOptimized(pkg, optimized)
        return ToolResult.success("Battery optimization is ${if (optimized) "on" else "off"} for $pkg.")
    }
}

/** `app.set_standby_bucket`: how freely an app may run in the background. */
class AppSetStandbyBucketTool(
    private val admin: AppAdmin,
) : ToolHandler {
    override val spec =
        adminSpec(
            "app.set_standby_bucket",
            "Set standby bucket",
            "Sets an app's standby bucket (am set-standby-bucket), from active (runs freely) to restricted. " +
                "Read the current one with adb.query: am get-standby-bucket <package>.",
            """$PACKAGE_PROP,"bucket":{"type":"string","enum":[${AppAdminArgs.STANDBY_BUCKETS.joinToString(",") { "\"$it\"" }}]}""",
            "\"package\",\"bucket\"",
            RiskTier.SENSITIVE,
        )

    override suspend fun targetPackage(call: ToolCall): String? = call.changedPackage()

    override suspend fun confirmationDetail(call: ToolCall): String =
        "Put ${call.arguments.string("package")} in the ${call.arguments.string("bucket")} standby bucket"

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val pkg = call.arguments.packageName()
        val bucket = call.arguments.string("bucket") ?: invalid("Give bucket")
        if (bucket !in AppAdminArgs.STANDBY_BUCKETS) invalid("Bucket must be one of ${AppAdminArgs.STANDBY_BUCKETS.joinToString()}")
        admin.setStandbyBucket(pkg, bucket)
        return ToolResult.success("$pkg is now in the $bucket standby bucket.")
    }
}
