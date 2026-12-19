# JavaDiff

> 北京大学《软件分析技术》课程项目

**基于双版本符号执行与 SMT 约束求解的 Java 程序语义差异检测及回归测试生成工具**

给定两个 Java 公开静态方法与输入范围，JavaDiff 判断是否存在同一组输入使两版方法在精确 JVM 语义（32/64 位定长位向量与一维基础类型数组 `QF_ABV`）下产生不同结果（含返回值及数组参数内容，支持带数组参数的 `void` 入口方法）。发现差异时，工具在常驻隔离子 JVM 中通过双 `URLClassLoader` 回放核实，并自动生成无外部依赖的 JUnit 5 回归测试（支持原始类型 `assertEquals`、数组 `assertArrayEquals` 与多反例生成）。

[课程项目报告 (LaTeX 源码)](report/report.tex) · [课程项目报告 (PDF)](report/report.pdf) · [开源库改编案例](examples/demo/LibraryCases.java) · [扩展多类型与数组案例](examples/demo/ExtendedCases.java) · [数组修改案例](examples/demo/ArrayMutationCases.java) · [评测清单](evaluation/cases.csv) · [归档实测结果](evaluation/results.csv)

## 目录结构

```text
JavaDiff/
├── build.gradle                         # Gradle 构建脚本（固定依赖与跨平台 Z3 原生库打包）
├── settings.gradle                      # 项目名称配置
├── gradlew / gradlew.bat                # Gradle Wrapper 9.7.1 启动脚本
├── gradle/wrapper/                      # Wrapper 配置与 SHA-256 校验信息
├── README.md                            # 使用指南、CLI 参考与复现说明
├── report/
│   ├── report.tex                       # 北京大学《软件分析技术》课程项目报告（LaTeX 源码）
│   ├── report.pdf                       # 编译后的课程项目报告 PDF
│   └── Makefile                         # Linux 下 XeLaTeX 编译脚本
├── src/
│   ├── main/java/javadiff/              # 核心源码（14 个模块：多类型、数组符号堆、循环摘要、Z3 求解、常驻回放池、测试生成与 CLI）
│   └── test/java/javadiff/              # 自动化验收与扩展测试（107 个测试实例）、测试固件与双基线评测驱动
├── examples/
│   ├── demo/                            # 单类路径示例与 30 组评测基础方法（同目录不同方法名，供 --classes 使用）
│   └── versions/                        # 双构建目录同名类示例（old/ 与 new/ 同含 store.Pricing，供 --old-classes/--new-classes 使用）
└── evaluation/
    ├── cases.csv                        # 30 组共 60 对评测用例清单（含 int/long/byte/char/boolean、一维数组与 void 入口）
    └── results.csv                      # 报告引用的逐例归档评测结果
```

## 构建与运行（Linux 环境）

在仓库根目录的 Bash 终端中执行下列命令。需要 **64 位 Linux（x86_64 或 ARM64）与 OpenJDK / Oracle JDK 17 或 21**，确保 `JAVA_HOME`、`java` 与 `javac` 指向同一套 JDK。首次构建需要访问 Gradle 发行站与 Maven Central，无需预先安装 Gradle、Z3 或 JUnit。

```bash
chmod +x ./gradlew
./gradlew clean test
```

该命令会自动拉取对应平台架构的 Z3 原生库、构建命令行分发包、编译示例并运行全部 107 个自动化测试。若仅需准备可执行程序与示例类，可运行：

```bash
./gradlew demo
```

### 1. 边界条件语义差异检测（单类路径示例）

以 [examples/demo/Shipping.java](examples/demo/Shipping.java) 中的单参数静态方法为例，`demo.Shipping#feeOld` 与 `demo.Shipping#feeNew` 仅将临界分支谓词从 `x >= 100` 修改为 `x > 100`：

```bash
./build/install/javadiff/bin/javadiff \
  --classes "build/demo" \
  --old "demo.Shipping#feeOld" \
  --new "demo.Shipping#feeNew" \
  --min 0 --max 200 --timeout-ms 10000 \
  --out "build/diff"
```

当方法名在类中无重载时可省略 `--arity` / `--sig` 由工具自动解析。预期首行输出 `DIFFERENT`（退出码 `1`），定位唯一反例 `[100]`（旧值 `0`，新值 `8`），并在 `build/diff/` 中生成 `result.json` 与 `JavaDiffRegressionTest.java`。

### 2. 等价重构验证（完整 32 位 / 64 位域）

```bash
./build/install/javadiff/bin/javadiff \
  --classes "build/demo" \
  --old "demo.ExtendedCases#safeAddLong" \
  --new "demo.ExtendedCases#xorAddLong" \
  --out "build/equivalent-long"
```

省略 `--min` 与 `--max` 时自动覆盖目标参数类型的完整值域（本例为完整 64 位有符号 `long` 域 $[-2^{63}, 2^{63}-1]^2$）。预期输出 `EQUIVALENT_IN_DOMAIN`（退出码 `0`），不生成测试文件。

### 3. 一维数组对比、独立参数域与多反例生成

```bash
# 数组方法对比（自动生成 assertArrayEquals 回归测试）
./build/install/javadiff/bin/javadiff \
  --classes "build/demo" \
  --old "demo.ArrayMutationCases#compactAndZero" \
  --new "demo.ArrayMutationCases#compactNoZero" \
  --max-array-len 5 \
  --out "build/diff-array"

# 指定每参数独立域与多反例（一次生成 3 条不同反例的 JUnit 测试方法）
./build/install/javadiff/bin/javadiff \
  --classes "build/demo" \
  --old "demo.Rules#inRange(int,int)" \
  --new "demo.Rules#exclusive(int,int)" \
  --domains "50..60,55..70" --max-witnesses 3 \
  --out "build/diff-multi"
```

### 4. 独立编译并运行生成的回归测试

```bash
javac --release 17 -encoding UTF-8 \
  -cp "build/demo:build/demo/junit.jar" \
  -d "build/regression" \
  "build/diff/JavaDiffRegressionTest.java"

java -jar "build/demo/junit.jar" execute \
  --class-path "build/demo:build/regression" \
  --select-class "demo.JavaDiffRegressionTest" \
  --details=summary --disable-banner --disable-ansi-colors
```

该测试在变更版本上应报告 `expected: <0> but was: <8>`（退出码 `1`）。生成的测试仅依赖被测新版本类与 JUnit，无需引入 JavaDiff 分析器、Z3 或旧版本类。

## 分析自定义方法

> **安全提示：请仅分析主动提供且可信的类。** 反例确认会在隔离的子 JVM 中反射调用目标方法，可能触发类初始化块（`<clinit>`）。子进程受超时强杀保护，但仍运行在当前用户权限下。

使用 `javac --release 17 -g -d build/targets YourClass.java` 编译待测代码（或直接传入已打包的 `.jar` 文件），通过 `--classes` 指定一个或多个由 `:` 分隔的目录或 `.jar` 路径。

### 双构建目录中的同名类对比

当新旧版本来自两次独立构建且保持相同的全限定类名与方法名时，使用 `--old-classes` 与 `--new-classes` 分别指定类路径。例如 [examples/versions/old/store/Pricing.java](examples/versions/old/store/Pricing.java) 与 [examples/versions/new/store/Pricing.java](examples/versions/new/store/Pricing.java) 均定义入口 `store.Pricing#quote`，差异仅位于私有辅助方法 `centsPerUnit` 的 `switch` 分支常量中：

```bash
javac --release 17 -g -d build/v1 examples/versions/old/store/Pricing.java
javac --release 17 -g -d build/v2 examples/versions/new/store/Pricing.java

./build/install/javadiff/bin/javadiff \
  --old-classes "build/v1" --new-classes "build/v2" \
  --old "store.Pricing#quote" --new "store.Pricing#quote" \
  --min 0 --max 50 --out "build/pricing"
```

### 命令行参数与返回状态

| 参数 | 约定 |
|---|---|
| `--classes` | 两版共用的类路径（支持目录或 `.jar`，可用平台路径分隔符 `:` 拼接多个条目） |
| `--old-classes`、`--new-classes` | 分别指定旧版与新版类路径（支持目录与 `.jar`），与 `--classes` 二选一 |
| `--old`、`--new` | 必填。格式为 `包名.类名#方法名` 或内联参数签名 `包名.类名#方法名(int[],int)`；公开嵌套类在 Bash 中用单引号括起，如 `'demo.Outer$Inner#fee'` |
| `--sig` | 可选。显式指定方法签名，兼容 Java 风格（如 `(int[],int)int`）或 JVM 描述符（如 `([II)I`）；省略且无重载时自动解析 |
| `--arity` | 可选（兼容旧版全 `int` 入口，支持 `0..16`），与 `--sig` 二选一 |
| `--min`、`--max` | 64 位有符号闭区间，默认覆盖各参数类型完整值域；不可与 `--domains` 同时使用 |
| `--domains` | 按参数位置分别指定范围，逗号分隔，支持 `lo..hi` 与 `*`（全类型范围），例如 `0..1024,*` |
| `--max-array-len` | 符号输入数组长度上界（$0 \le \text{len} \le N$），默认 `8`，允许范围 `0..64` |
| `--max-witnesses` | 最多生成的不同已确认反例个数，默认 `1`，允许范围 `1..32` |
| `--timeout-ms` | 正的 32 位整数，默认 `10000`。整次分析共享总预算 |
| `--max-unroll` | 单次方法调用每条路径最多经过的回边数，默认 `32`（`0..4096`）；命中精确循环摘要的循环不消耗该预算 |
| `--out` | 输出目录，默认 `build/diff`。复用目录会自动清理上次带生成标记的测试文件并刷新 `result.json` |
| `--help` | 打印命令行用法并以退出码 `0` 退出 |

**支持的类型与字节码范围**：
- **支持类型**：`int`、`long`、`boolean`、`byte`、`short`、`char` 及对应一维数组 `int[]`、`long[]`、`boolean[]`、`byte[]`、`short[]`、`char[]`；同时检测返回值与数组参数的内容变化，并在参数包含数组时支持 `void` 入口方法。
- **支持指令与内建纯函数**：完整 32/64 位算术、位运算、移位、窄化/拓宽转换（`I2L`/`L2I`/`I2B`/`I2S`/`I2C`）、`LCMP`、栈重排（`DUP*`/`POP2`/`SWAP`）、`NEWARRAY`/`ARRAYLENGTH`/`*ALOAD`/`*ASTORE`、`IFNULL`/`IFNONNULL`/`IF_ACMP*`、`TABLESWITCH`/`LOOKUPSWITCH`、同版本类路径静态辅助调用，以及 `Math.min`/`max`/`abs`（`int`/`long`）、`Integer.compare`/`compareUnsigned`/`signum`/`bitCount`/`numberOfLeadingZeros`/`numberOfTrailingZeros`、`Long.compare`/`compareUnsigned`/`signum`。
- **路径级安全降级**：无法排除除零、负数组长度、空指针或数组越界时，工具记录不完备诊断并在安全子域继续搜索（仍可能在其他安全分支确认 `DIFFERENT`，但绝不会误判 `EQUIVALENT_IN_DOMAIN`）。
- **暂不支持**：一般对象实例、多维数组、静态/实例字段读写、浮点类型、显式 `try-catch` 异常处理、并发与本地方法。

| 首行状态 | 退出码 | 含义 |
|---|---:|---|
| `EQUIVALENT_IN_DOMAIN` | 0 | 在给定域与数组长度上界内，全部可行输入均已覆盖，且两版结果（返回值及数组参数内容）完全一致 |
| `DIFFERENT` | 1 | 至少找到一个经独立子 JVM 确认的反例，并生成 JUnit 5 回归测试 |
| `ERROR` | 2 | 参数非法、类路径或签名错误、运行环境或写文件失败，详情见标准错误流 |
| `UNKNOWN` | 3 | 触发不支持结构、除零/越界风险、超时、求解未知、资源或展开上限、回放失败，绝不据此断言一致 |

## 复现实验与编译 LaTeX 报告

```bash
# 运行 30 组共 60 对双基线对照实验（结果写入 build/experiment/results.csv，不覆盖归档文件）
./gradlew experiment

# 运行数组求解策略对比（纯数组理论 vs 长度枚举 vs 两阶段策略）
./gradlew experiment --args="--ablation"

# 编译正式课程项目报告（需要 TeX Live / XeLaTeX）
make -C report
```

## 构建环境、跨平台说明与常见问题

- **依赖版本锁定**：[build.gradle](build.gradle) 固定 Java 17 编译目标、ASM 9.8、Z3 4.15.4（`org.sosy-lab:javasmt-solver-z3`）、Gson 2.13.1 与 JUnit Platform Console Standalone 1.12.2（Jupiter 5.12.2）。Gradle Wrapper 9.7.1 校验值见 [gradle-wrapper.properties](gradle/wrapper/gradle-wrapper.properties)。
- **网络镜像**：若 Gradle 官方下载超时，可在本地将 `distributionUrl` 临时替换为 `https\://repo.huaweicloud.com/gradle/gradle-9.7.1-bin.zip` 并保留原有 `distributionSha256Sum`。
- **跨平台兼容**：macOS（x86_64 / ARM64）命令与 Linux 一致；Windows PowerShell 将 `./gradlew` 换为 `.\gradlew.bat`、`javadiff` 换为 `javadiff.bat`、类路径分隔符 `:` 换为 `;`（需已安装 VC++ 运行库）。分发运行时须保留完整的 `build/install/javadiff` 目录（含 `lib/` 下的平台 Z3 原生库）。
- **内置资源上限**：静态调用最大深度 `8`、单次方法调用返回状态上限 `4096`、单次比较 ASM 节点解释步数上限 `200000`。
