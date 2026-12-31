package com.tyranor.next.core.engine.builtin

import android.content.Context
import com.core.engine.LaunchContract
import com.core.nativeplugin.NativeRuntimePack
import com.core.ocs2.Ocs2Activity
import com.tyranor.next.core.engine.EngineType
import com.tyranor.next.core.game.launch.LaunchResult
import com.tyranor.next.core.game.launch.Ocs2LaunchFiles
import com.tyranor.next.core.game.model.ScanGame
import com.tyranor.next.core.settings.ResolvedEngineSettings
import kotlinx.coroutines.delay
import java.io.File

/**
 * OCS2（CatSystem2）内置宿主：NativeActivity + loader。
 * 准备阶段校验游戏目录、按游戏哈希准备私有目录并原子写入 `files/ocs2/launch.cfg`；
 * 令牌经共享 extras 写入 Intent，分发后由协调器回查 `files/ocs2/launch-error.txt`。
 */
internal val ocs2Adapter = FixedHostAdapter(
    EngineType.CATSYSTEM2,
    BuiltinLaunchPlan(Ocs2Activity::class.java, NativeRuntimePack.PACK_OCS2),
    prepareLaunchAction = { context, game, path, _, _ ->
        prepareOcs2Launch(context, game, path)
    },
) { _, game, path, _, intent ->
    intent.putExtra(LaunchContract.PATH, path)
    intent.putExtra(LaunchContract.GAME_PATH, path)
    intent.putExtra(LaunchContract.PROJECT_ROOT, path)
    intent.putExtra(LaunchContract.GAME_DIR, path)
    intent.putExtra(LaunchContract.ROOT_URI, game.uri)
    intent.putExtra(LaunchContract.LAUNCH_TARGET, game.launchTarget)
    intent.putExtra(LaunchContract.LAUNCH_MODE, LaunchContract.LAUNCH_MODE_OCS2)
    intent
}

private suspend fun prepareOcs2Launch(
    context: Context,
    game: ScanGame,
    path: String,
): BuiltinPrepareResult {
    if (!awaitOcs2Exit({ Ocs2LaunchFiles.isRunning(context) })) {
        return BuiltinPrepareResult(failure = LaunchResult.Failure.Ocs2AlreadyRunning)
    }
    val gameDirectory = File(path)
    if (!gameDirectory.isDirectory || !gameDirectory.canRead()) {
        return BuiltinPrepareResult(failure = LaunchResult.Failure.GameDirUnresolved)
    }
    val token = Ocs2LaunchFiles.write(
        filesDir = context.filesDir,
        gameIdentity = game.uri,
        gameDirectory = gameDirectory,
        rootUri = game.uri,
    ) ?: return BuiltinPrepareResult(failure = LaunchResult.Failure.Ocs2LaunchConfigUnavailable)
    return BuiltinPrepareResult(dispatchToken = token)
}

/** 划掉任务后进程列表可能仍保留旧宿主。只有确认进程退出才能覆盖 launch.cfg。 */
internal suspend fun awaitOcs2Exit(
    running: () -> Boolean?,
    pause: suspend () -> Unit = { delay(100) },
): Boolean {
    repeat(25) {
        if (running() == false) return true
        pause()
    }
    return running() == false
}
