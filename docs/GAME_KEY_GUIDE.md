# `game-key.json` 使用指南与密钥获取说明

本文说明 ocs2 引擎中用户自备 `game-key.json` 的用途、格式、放置方式、行为边界，以及密钥的合法获取方式。

> 本文是工作区内的本地使用指南，不随仓库提交。不要把真实的 `game-key.json` 或密钥提交到 GitHub、issue、日志或公开记录中。

## 1. 什么时候需要它

`game-key.json` 用于给**加密的 KIF 归档**提供用户自备的归档名密钥材料（archive names key / name seed），也可通过可选的 `fwp_key` 字段为 FrontWing `.int.FWP` 安装介质提供 40 字节变换密钥。

大多数情况下**不需要**这个文件：

- 游戏数据是普通明文归档或明文名重打包副本：引擎无需密钥，**不会读取** `game-key.json`。
- 发行版主程序可以被引擎静态读取（普通未加壳的 `cs2.exe`/引擎程序）：引擎会自动从程序资源派生密钥，**缺失 `game-key.json` 时静默使用原有派生逻辑**。
- 只有当游戏包含加密归档，而主程序加壳/受保护导致静态密钥不可得（例如《ガールズ be アンビシャス！》的 `gba.exe` 情况），才需要用户自备密钥文件，或改用明文名解包副本。

另外，`game-key.json` 只解决**密钥材料**问题，不能把光盘镜像变成可挂载目录：游戏目录必须已经是包含 `config/startup.xml` 与 `.int`/`.int.FWP` 的解包目录。源目录只有 `.mdf/.mds` 时，需要先用你自己的合法流程得到解包目录。对 `.int.FWP` 介质，还需同目录提供游戏自带的 `fwinstps.dll`（引擎只读其变换表，不执行 DLL）和 `fwp_key`；若目录中已有安装好的同名 `.int`，引擎优先使用 `.int`，不需要 `fwp_key`。

## 2. 放置位置

固定放在游戏根目录，文件名必须完全一致：

```text
<game_dir>/game-key.json
```

其中 `<game_dir>` 是你传给 `--game-dir` 的目录，或宿主（独立 APK / TyranorNext）使用的游戏目录。该目录通常应包含：

```text
<game_dir>/
  config/startup.xml
  *.int
  game-key.json
```

宿主侧不需要修改 `launch.cfg`、JNI、Intent 或申请新权限；引擎库在检测到加密归档且需要密钥时会自动在同一游戏根目录查找该文件。若游戏目录是只读介质，请把游戏数据复制到可写目录后再放 `game-key.json`。

## 3. JSON 格式

文件必须是 UTF-8 JSON，严格对象，大小不超过 **4096 字节**，普通文件（拒绝符号链接和目录），字段必须符合以下规则：

```json
{
  "format": 1,
  "name_seed": "0x1234abcd"
}
```

或使用口令（**二选一，不能同时出现**）：

```json
{
  "format": 1,
  "passphrase": "你的口令文本"
}
```

如果需要从 `.int.FWP` 安装介质直接读取，再增加 `fwp_key`（可以和上述任一名称密钥字段同时出现，也可以单独出现）：

```json
{
  "format": 1,
  "passphrase": "你的口令文本",
  "fwp_key": "你的启动密码文本（CP932 编码必须恰为 40 字节）"
}
```

### `name_seed`（推荐、最直接）

- 32 位无符号整数（0..=4294967295），可以直接写 JSON 整数，也可以写成十进制字符串或 `0x`/`0X` 十六进制字符串（1–8 个十六进制位）。
- 含义是**归档名 seed**（也就是把 `V_CODE`/`V_CODE2` 或口令字节按下面折叠加法得到的 32 位值），不是 MT19937 首次输出，也不是逐条目名称键。
- 对标准加密布局和 Legacy 32 字节名称布局都适用。

示例：

```json
{ "format": 1, "name_seed": 305441741 }
{ "format": 1, "name_seed": "305441741" }
{ "format": 1, "name_seed": "0x1234abcd" }
```

### `passphrase`

- 非空字符串，必须能严格编码为 **CP932/Shift_JIS**；拒绝 Unicode 控制字符（包括 `U+0080` 等 C1 控制字符）和 NUL。
- 引擎按现有 `verification_seed` 规则把 CP932 字节折叠成 32 位 seed。
- 如果口令包含无法写入 JSON 或无法用 CP932 表示的任意二进制，请先在本地转换成 `name_seed` 再使用 `name_seed` 字段。

### `fwp_key`（FrontWing `.int.FWP` 安装介质）

- 字符串，按 **CP932/Shift_JIS** 编码后必须恰好为 40 字节；空串、控制字符、非 CP932 文本、其他长度或非字符串类型都会被拒绝。
- 通常就是原安装器要求的启动密码文本（源目录若附带启动密码文本，请自行确认其编码为 CP932 语义后填入；不要把真实密码写入仓库或公开记录）。
- 变换表从游戏根目录的 `fwinstps.dll` 只读结构化提取，不内置到仓库；`.int.FWP` 缺少 `fwp_key` 返回 `FWP installation media ... needs a 40-byte fwp_key`，缺少/不可用 `fwinstps.dll` 返回 `FWP transform table unavailable ...`。
- 已安装的同名 `.int` 始终优先，不需要 `fwp_key`/`fwinstps.dll`；`.int.FWP` 一律按安装介质变换处理。

### 严格校验与常见错误

- `format` 必须为 `1`；未知字段、重复字段、`name_seed` 与 `passphrase` 同时出现、没有任何密钥字段、非法数值、超限文件、符号链接/非普通文件都会被拒绝；`fwp_key` 可单独出现或与其中一个名称密钥字段同时出现。
- 文件只在存在加密归档且 `NamesKeyMode::Auto` 需要名称密钥，或存在 `.int.FWP` 安装介质且 `Auto` 需要介质密钥时读取/解析；如果游戏全是明文归档且没有 `.int.FWP`，损坏的文件也会被忽略。
- 错误信息只包含 `game-key.json` 和固定原因码，不会打印 seed/口令/`fwp_key` 或绝对路径。常见原因码：
  - `invalid_json`：不是合法 JSON，或存在尾随内容；
  - `unknown_field` / `duplicate_field`：字段拼写错误或重复；
  - `missing_format` / `invalid_format`：缺少或不是 `format: 1`；
  - `missing_key_material` / `multiple_key_material`：没有任何密钥字段，或 `name_seed` 与 `passphrase` 同时出现；
  - `invalid_name_seed`：超出 32 位/不是允许的十进制或十六进制字符串；
  - `invalid_passphrase`：空串、非 CP932、含控制字符或类型不对；
  - `invalid_fwp_key`：`fwp_key` 不是恰为 40 字节 CP932 的非控制字符串；
  - `too_large` / `symlink_rejected` / `not_regular_file` / `unreadable`：文件形态不合规。

## 4. 引擎读取优先级

在默认 `NamesKeyMode::Auto` 下：

| 情况 | 行为 |
| --- | --- |
| 游戏全是明文名/明文归档 | 不读取、不解析 `game-key.json`（损坏也不影响） |
| 有加密归档，存在有效 `game-key.json` | 使用用户提供的 32 位 seed（覆盖从 exe 派生的结果，标准/Legacy 布局都适用） |
| 有加密归档，没有 `game-key.json` | 静默回退原有 exe 资源派生逻辑，行为与以前一致 |
| 有加密归档，存在但无效的 `game-key.json` | 返回 `invalid game-key.json: <reason>`，不会静默回退到 exe；修正或删除文件后重试 |
| 存在 `.int.FWP` 安装介质（无同名 `.int`） | 读取 `fwp_key`（或用 `Options.fwp_key`），从 `fwinstps.dll` 只读变换表并虚拟挂载为 `.int`；缺键/缺表返回 `FwpKeyUnavailable` / `FwpTableUnavailable` |
| 同时存在已安装 `.int` 与 `.int.FWP` | 始终使用已安装 `.int`，不需要 `fwp_key`/`fwinstps.dll` |
| 调用方显式使用 `NamesKeyMode::Provided` / `Seed` / `Disabled` | 不读取 `game-key.json`，保持调用方/API 语义；挂载 `.int.FWP` 时需自行设置 `Options.fwp_key` |
| 两种来源都拿不到密钥 | 返回 `archive ... needs a names key` 或 `FWP installation media ... needs a 40-byte fwp_key` 错误，并提示合法数据/密钥路径 |

注意：`Auto` 模式下有效用户文件优先于 exe 派生；不想要文件覆盖时，删除或改名 `game-key.json` 即可恢复默认派生。

## 5. 密钥如何获取

引擎本身**不会**执行原版 Windows 程序/DLL，不内置任何游戏密钥，不从网络获取密钥，也不做口令穷举或绕过保护壳。合法可用的来源只有以下几类：

### 5.1 不需要密钥的情况（优先）

1. **普通未加壳发行版**：直接让引擎从游戏自己的可执行文件资源派生，不放 `game-key.json`。
2. **已有明文名/已解包数据副本**：如果手中已有明文名重打包的 `.int` 数据目录（例如之前用于测试的 `playtest-galsbe-run` 形态），默认 `--fes-boot` 直接可读，无需密钥文件；这还绕开了加壳原盘本身无法解包的问题。
3. **原盘仅有 `.mdf/.mds` 的情况**：先用你自己的合法安装/解包流程得到包含 `.int` 的游戏目录；仅把 `game-key.json` 放在只含镜像的目录里不能启动。

### 5.2 已有合法密钥材料时

密钥文件需要的是**32 位归档名 seed**或其对应的**明文口令**；若读取 `.int.FWP` 安装介质，还需要原安装启动密码对应的 40 字节 CP932 文本作为 `fwp_key`（来自用户自己合法持有的游戏资料/启动密码文本）：

- 如果你已经从自己的解包/研究流程得到 32 位 seed，直接填 `name_seed`。
- 如果你得到的是可打印的明文口令（`V_CODE`/`V_CODE2` 解密后的代码文本），可以直接填 `passphrase`，或先在本地把它折算成 `name_seed`。
- 如果你是数据提供方/授权方直接提供了 `game-key.json`，确认内容合法且与游戏数据版本/发行版匹配后使用；不要公开分享或提交密钥文件。

口令字节折叠为 32 位 seed 的规则与引擎内 `verification_seed` 相同（仅作格式换算，不涉及从加壳程序提取口令）：

```python
def name_seed_of_passphrase(text: str) -> int:
    data = text.encode("cp932")  # 必须严格可编码；不能包含控制字符
    seed = 0xFFFFFFFF
    for byte in data:
        seed ^= byte << 24
        for _ in range(8):
            if seed & 0x80000000:
                seed = ((seed << 1) ^ 0x04C11DB7) & 0xFFFFFFFF
            else:
                seed = (seed << 1) & 0xFFFFFFFF
        seed = (~seed) & 0xFFFFFFFF
    return seed

print(hex(name_seed_of_passphrase("你的明文口令")))
```

将输出填入 `name_seed` 即可。

### 5.3 无法直接取得时

对于加壳发行版（例如《ガールズ be アンビシャス！》的原 `gba.exe`），静态资源提取可能无法得到可读口令：

- 优先使用明文名/已解包数据副本（无需密钥）；
- 或使用你自己合法持有的解包工具/数据来源提供的密钥材料；
- 本指南不提供从加壳可执行文件破解、注入执行、内存转储、暴力穷举或绕过保护的步骤；引擎也不会自动做这些事。

## 6. 验证与排错

1. 把 `game-key.json` 放到游戏根目录，确认文件名大小写和位置正确。
2. 用默认参数启动（不要加额外密钥参数）：

```sh
cs2-player --game-dir "/path/to/unpacked/game" --fes-boot
```

3. 如果日志显示 `invalid game-key.json: <reason>`，按上面的原因码修正文件格式/权限/大小/符号链接。
4. 如果 JSON 合法但密钥内容不对：KIF 的名称混淆没有认证标签，**错误 seed 无法可靠识别为错误**；可能出现名称乱码、找不到归档成员或后续解析失败。请核对 seed/口令与数据版本，或删除文件先使用明文名副本。
5. 可在不启动窗口的情况下做只读资源检查（同样会读取 `game-key.json`）：

```sh
cs2-player --game-dir "/path/to/unpacked/game" --preflight
```

## 7. 安全与边界

- `game-key.json` 只包含用户自己的密钥材料；不要提交到仓库（根 `.gitignore` 已忽略 `game-key.json`）、聊天、issue 或截图中。
- 文件只在本地真实目录生效；Android SAF/内容 URI 不支持，宿主需要传入真实可读的目录路径；不需要新增权限或修改宿主代码。
- 引擎只读该文件，不写回游戏目录，不读取其他位置的同名文件，不执行任何外部程序。
- 默认参数、`--strict-compat`、显式 `--compat-cst-xor-zlib` 与既有 `NamesKeyMode` 行为不因本文件改变；`fwp_key` 只在 `Auto` 模式遇到 `.int.FWP` 或加密归档需要密钥时读取。
- `fwp_key` 与 `name_seed` 一样没有认证标签：长度合法但内容错误可能产生乱码条目并在后续结构解析失败；`.int.FWP` 变换表不内置，需游戏自带 `fwinstps.dll`，引擎不执行该 DLL。
