# JavaDiff

给两个 Java 静态整数方法同一组输入，检查它们能否返回不同的整数。发现差异时，JavaDiff 在独立 JVM 中核实输入和返回值，再生成一条以旧行为为期望的 JUnit 5 测试。

[中文项目报告](REPORT.md) · [开源库改编案例](examples/demo/LibraryCases.java) · [评测清单](evaluation/cases.csv) · [实测结果](evaluation/results.csv)

## 在 Windows PowerShell 中运行

在仓库根目录执行下列命令。需要 **64 位 JDK 17 或 21**，请让 `JAVA_HOME`、`java` 和 `javac` 指向同一套 JDK。首次构建需要访问 Gradle 发行站和 Maven Central。

```powershell
.\gradlew.bat clean test
```

这个命令会构建命令行程序、编译示例并运行全部自动化测试。只想准备程序和示例时，可用 `.\gradlew.bat demo`。无需单独安装 Gradle、Z3 或 JUnit。

### 1. 找到运费变化

[运费示例](examples/demo/Shipping.java)把免运费条件从 `x >= 100` 改成了 `x > 100`。

```powershell
.\build\install\javadiff\bin\javadiff.bat --classes "build/demo" --old "demo.Shipping#feeOld" --new "demo.Shipping#feeNew" --arity 1 --min 0 --max 200 --timeout-ms 10000 --out "build/diff"
```

预期首行为 `DIFFERENT`，退出码为 **1**。输入 `100` 时旧值为 `0`，新值为 `8`。查看 `build/diff/result.json` 可获取输入域、两侧轨迹、计数和测试文件名。

### 2. 检查等价重写

```powershell
.\build\install\javadiff\bin\javadiff.bat --classes "build/demo" --old "demo.Shipping#feeOld" --new "demo.Shipping#feeRewrite" --arity 1 --out "build/equivalent"
```

省略上下界时覆盖整个 `int` 域。预期得到 `EQUIVALENT_IN_DOMAIN`，退出码为 **0**。这里用了不同的输出目录，以保留第一步生成的测试。

### 3. 单独运行第一步的回归测试

```powershell
javac --release 17 -encoding UTF-8 -cp "build/demo;build/demo/junit.jar" -d "build/regression" "build/diff/JavaDiffRegressionTest.java"
java -jar "build/demo/junit.jar" execute --class-path "build/demo;build/regression" --select-class "demo.JavaDiffRegressionTest" --details=summary --disable-banner --disable-ansi-colors
```

本例应出现 `expected: <0> but was: <8>`，JUnit 退出码为 **1**。这表明新版本改变了基准行为。测试只调用新方法，运行时只需新类及其依赖和 JUnit。`clean test` 会自动捕获这个预期失败，再把该方法恢复为旧逻辑，确认同一份测试通过。

## 分析自己的方法

**只分析你主动提供且可信的类。** 回放会在子 JVM 中执行两个方法，也可能执行类初始化代码。子进程有超时限制，仍拥有当前用户的文件和网络权限。

用 `javac -g -d build/targets YourClass.java` 编译后，把 `--classes` 改成 `build/targets`，按实际包名填写方法选择器。同一个目录里，可以比较同一类的不同方法或不同类的同名方法。

### 两次构建的类名和方法名都相同

把[旧版](versions/old/Pricing.java)和[新版](versions/new/Pricing.java)分别编译。两个入口都是 `store.Pricing#quote`，变化只在私有方法的 `case 20` 中。

```powershell
javac --release 17 -g -d build/v1 versions/old/Pricing.java
javac --release 17 -g -d build/v2 versions/new/Pricing.java
.\build\install\javadiff\bin\javadiff.bat --old-classes "build/v1" --new-classes "build/v2" --old "store.Pricing#quote" --new "store.Pricing#quote" --arity 2 --min 0 --max 50 --out "build/pricing"
```

预期找到 `plan = 20` 且 `units > 0` 的反例。回放时两个 class loader 各自加载对应版本的类和辅助方法。生成测试只需放在新版本的 classpath 上运行。

### 参数和返回状态

| 参数 | 约定 |
|---|---|
| `--classes` | 两个方法共用的 class 目录，指向包目录的上一级 |
| `--old-classes`、`--new-classes` | 分别指定旧版和新版的 class 目录。与 `--classes` 二选一 |
| `--old`、`--new` | 必填。引号内写 `包名.类名#方法名`。公开嵌套类用二进制名，例如 `'demo.Outer$Inner#fee'` |
| `--arity` | 必填。两侧均为 1 至 3 个 `int` 参数，按位置匹配 |
| `--min`、`--max` | 分别默认为 `-2147483648`、`2147483647`。每个参数独立取同一闭区间中的值，允许上下界相等 |
| `--timeout-ms` | 正的 32 位整数，默认 10000。整次比较共用预算，含求解和候选回放 |
| `--max-unroll` | 每次调用中每条路径最多经过多少次 back edge。默认 32，可设为 0 至 4096。已求出精确 loop summary 的循环不消耗次数 |
| `--out` | 默认为 `build/diff`。建议每个要保留的结果使用独立目录 |
| `--help` | 显示用法，退出码 0 |

入口类和方法须公开，方法为 `public static`、返回 `int`，具有确定性、无副作用且正常返回。

- 支持局部变量、嵌套条件、短路、提前返回、整数 `switch`、`for`、`while`、`do-while`。支持同一版本目录内只接收并返回 `int` 的静态辅助方法，以及 `Math.min(int,int)` 和 `Math.max(int,int)`。
- 整数加减乘、取负、除法、余数、位运算、移位和六种比较遵循 JVM 32 位语义。若不能排除除数为零，返回 `UNKNOWN`。
- 暂不模拟对象、数组、字段读写、浮点、异常处理和并发。支持范围以编译出的 bytecode 为准。

| 首行状态 | 退出码 | 含义 |
|---|---|---|
| `EQUIVALENT_IN_DOMAIN` | 0 | 在给定域和上述前提下，全部可行路径组合均已排除返回值差异 |
| `DIFFERENT` | 1 | 已有一个经 JVM 确认的反例，生成回归测试 |
| `ERROR` | 2 | 参数、类路径、方法签名、运行环境或输出出错，检查标准错误流 |
| `UNKNOWN` | 3 | 结构不支持、超时、求解未决、资源上限或回放失败，不能据此断言一致 |

`result.json` 使用 UTF-8。`comparison` 给出方法及实际范围，`stats` 记录路径数、组合数、求解与回放次数和毫秒耗时。未完成时查看 `reason`。只有 `DIFFERENT` 含 `counterexample` 和相对于输出目录的 `testFile`。复用目录会更新 `result.json` 并清理上一次带生成标记的测试。默认类名为 `JavaDiffRegressionTest`，重名时改用 `JavaDiffBaselineTest`。无法解析输出路径或写文件时以标准错误流为准。

## 复现实验

```powershell
.\gradlew.bat experiment
```

读取 [30 对样例](evaluation/cases.csv)，做小范围穷举或已知反例核对、符号比较、同预算随机测试、独立回放和生成测试验证。大范围的等价依据见[报告](REPORT.md)。新结果写到 `build/experiment/results.csv`，各编号子目录中保留该次 JSON 和生成的测试。仓库内的 [evaluation/results.csv](evaluation/results.csv) 是报告所用的一次实测记录。

## 构建环境与常见问题

- [构建脚本](build.gradle)固定 ASM 9.8、Z3 4.15.4、Gson 2.13.1 以及 JUnit Platform Console Standalone 1.12.2（Jupiter 5.12.2）。Java 编译目标为 17。Gradle 9.7.1 的版本与 SHA-256 校验值见 [gradle-wrapper.properties](gradle/wrapper/gradle-wrapper.properties)。
- 如果 Gradle 官方下载跳转后持续超时，可在本地将上面文件的 `distributionUrl` 暂时改为 `https\://repo.huaweicloud.com/gradle/gradle-9.7.1-bin.zip`，保留 `distributionSha256Sum`。本项目核对过该镜像文件与官方 SHA-256 一致。
- 在 Windows x64 上验证了 JDK 17 和 21。构建脚本也可选择 [Z3 的 Windows、Linux、macOS x64 或 ARM64 包](https://repo.maven.apache.org/maven2/org/sosy-lab/javasmt-solver-z3/4.15.4/)。其他平台组合未实测。Linux 和 macOS 使用 `./gradlew`、`build/install/javadiff/bin/javadiff`，Java 类路径分隔符用 `:`。
- 若原生库加载失败，在运行平台重新执行 `clean test`。保留整个 `build/install/javadiff` 目录，启动脚本和 `lib` 内的两个原生库要一起使用。Windows 上还需可用的 Microsoft Visual C++ 运行库。
- 找不到方法时，检查 `--classes` 是否指向包的根目录，以及类、方法、参数和返回类型。PowerShell 中给选择器加引号，含 `$` 的嵌套类名用单引号。
- `jump` 表示字节码条件跳转成立，`fall-through` 表示顺序向下执行。编译器常把源码条件取反后跳转。没有行号时，轨迹会给出方法签名和 ASM 指令表索引。
- 在执行中、求解前后和回放时检查预算，启动和清理可能使实际耗时略超预算。静态调用最多深入 8 层，每次方法调用最多记录 4096 个合并后的返回状态，每次比较最多处理 200000 个 ASM 节点。若触及循环上限，可调整 `--max-unroll`。即使其他路径被截断，已由 JVM 验证的差异依然有效，此时 `reason` 会注明截断位置。
