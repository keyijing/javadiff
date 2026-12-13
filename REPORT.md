# JavaDiff 项目报告

**基于双版本符号执行与 SMT 约束求解的 Java 程序语义差异检测及回归测试生成工具**

北京大学《软件分析技术》自选项目

## 1. 问题定义

审查一段缓冲区扩容代码时，开发者把 `while (bytes < required)` 改成了 `while (bytes <= required)`。大多数请求得到的容量相同，但恰好请求 64 字节时，新版本可能分配 128 字节。怎样系统地找出这种变化，并留下一个以后能重复运行的测试？

设旧方法为 `f`，新方法为 `g`，参数个数为 `n`，输入范围为 `D = [min,max]ⁿ`。JavaDiff 要回答的问题是

```text
是否存在 x ∈ D，使 f(x) ≠ g(x)？
```

满足条件的输入称为 **counterexample（反例）**。两个方法必须用同一组输入。比如旧版 `return amount`，新版只把参数改名为 `price`。若用两个互不相关的变量 `a` 和 `b`，Z3 可以让 `a = 0`、`b = 1` 来满足 `a ≠ b`，但这比较了两张不同订单。把两个参数都记作 `x0`，差异条件变成 `x0 ≠ x0`，就不会误报。

### 1.1 接受什么输入

- 入口是公开类的 `public static` 方法，参数为 1 至 3 个 `int`，返回值为 `int`。按位置匹配参数，名称可以不同。可以从一个目录中选择两个方法，也可以给出两次构建的目录，比较同名类的同名方法。
- 每个参数独立取值，默认覆盖 `[-2147483648,2147483647]`。允许上下界相等，拒绝空区间。
- 前提是方法确定、无副作用且在输入范围内正常返回，类初始化成功且不干扰结果。回放会运行目标代码，只应提供可信的类。

### 1.2 结果意味着什么

| 结果 | 判断依据 |
|---|---|
| `DIFFERENT` | 找到一组输入，实际调用两个方法得到了不同的返回值，且都与分析预测一致 |
| `EQUIVALENT_IN_DOMAIN` | 所有输入均已覆盖，Z3 排除了指定范围内的返回值差异 |
| `UNKNOWN` | 尚无已确认的反例，同时存在未覆盖路径、求解超时、回放失败或不支持的操作 |
| `ERROR` | 参数、方法签名、class 目录、运行环境或文件操作出错 |

结论只涵盖指定输入范围内的返回值。行为变化可能来自有意调整的业务规则，是否接受它由开发者决定。JavaDiff 默认把旧版的返回值写成 JUnit 5 回归测试的期望值。

## 2. 实现方法

JavaDiff 先用 **Symbolic Execution** 表示程序的分支条件和返回值，再让 **SMT solver** Z3 寻找能使两版结果不同的输入。最后启动独立 JVM 验证这个输入。

```text
          两版 .class 文件、方法名、参数个数、输入范围
                              │
                        ASM 读取指令
                              │
                    共享输入 x0, x1, …
                       ╱             ╲
                  old CFG          new CFG
                      │                │
                PC, R, trace     PC, R, trace
                       ╲             ╱
                        Z3 差异查询
                              │
          ┌───────────────────┼──────────────────┐
         SAT                UNSAT              UNKNOWN
          │                   │                  │
       JVM 回放            检查覆盖范围           保留原因
          │                   │
   确认差异并生成测试      覆盖完整才判为一致
```

### 2.1 从 bytecode 构建 CFG

[Target](src/main/java/javadiff/Target.java) 根据类名、方法名和参数个数定位方法。例如 `demo.LibraryCases#capacity` 接受两个 `int`，要求 JVM 的 method descriptor 为 `(II)I`。加载时不触发类初始化。工具检查类和方法的访问权限，再用 [ASM](https://asm.ow2.io/) 读取指令。

普通指令连到下一条，`GOTO` 连到目标，`IRETURN` 结束路径。这些边直接构成 **CFG（Control Flow Graph）**。条件跳转有两条边，输出中的 `jump` 表示跳到目标，`fall-through` 表示继续执行下一条。短路逻辑也由 CFG 决定。例如 `0 <= x && x <= limit` 在 `x < 0` 时跳过第二项。整数 `switch` 为每个 key 建立相等条件，`default` 要求所有 key 都不匹配。

### 2.2 用表达式执行代码

通常运行 `int y = x + 1` 时，输入 5 就得到 6。Symbolic Execution 把输入记为 `x0`，先保留表达式 `y = x0 + 1`。从方法入口到当前指令需要同时满足的条件称为 **path condition（PC）**，初值为 `true`。

[SymbolicExecutor](src/main/java/javadiff/SymbolicExecutor.java) 对每个待执行状态保存以下信息。

| 状态 | 作用 |
|---|---|
| 当前位置 | 指令在 ASM 指令表中的编号，以及本次调用已经向后跳转了多少次 |
| `locals` | 参数和局部变量当前对应的表达式。`ILOAD` 读取，`ISTORE` 更新，`IINC` 加上指令中的常量 |
| `stack`（JVM operand stack） | 保存计算中的值。例如 `ISUB` 先取出右边的数，再取出左边的数，把左减右的结果放回栈顶。`DUP` 复制栈顶，`POP` 移除栈顶 |
| `condition` | 当前 PC。遇到条件 `c` 后，两条边分别加入 `c` 和 `¬c` |
| `trace` | 保存源码行、指令、分支方向和调用位置，供找到输入后还原实际路径 |

这里使用课上介绍的 **eager evaluation**。每次分支时就检查 `D ∧ PC ∧ c` 和 `D ∧ PC ∧ ¬c`。只有 Z3 明确返回 `UNSAT` 才剪掉对应分支。例如 `x > 0 && x < 0` 不可能同时成立，执行器不会把这个分支中的不同常量当成反例。两条可行分支分别复制 `locals` 和 `stack`，其中的 Z3 表达式不可变，可以共享。

对于 `INVOKESTATIC`，将实际参数的表达式传入被调用方法，为它单独建立 `locals` 和 `stack`，返回时把结果放回调用者的栈顶。被调用方法必须能在对应版本目录里找到，参数和返回值为 `int`。`Math.min(int,int)` 和 `Math.max(int,int)` 直接使用等价的条件表达式。递归和多层调用有深度限制，超限会报告原因。

### 2.3 精确表示 Java int

如果使用数学整数，`x + 1 > x` 恒真。真实 JVM 中，`2147483647 + 1` 溢出成 `-2147483648`，恰好是这个判断唯一的反例。为保留这种行为，JavaDiff 使用 Z3 的 **32-bit bit-vector**。

[IntOps](src/main/java/javadiff/IntOps.java) 按以下规则解释整数运算。

- 加、减、乘、取负只保留低 32 位，等价于模 2³² 运算。`-Integer.MIN_VALUE` 因此仍是 `Integer.MIN_VALUE`。
- 六种比较以及输入上下界都按 signed int 解释。按位与、或、异或直接作用在 32 个 bit 上。移位距离只用低 5 位，`>>` 保留符号位，`>>>` 在高位补零。
- `/` 使用 `bvsdiv`，向零截断。`%` 使用 `bvsrem`，非零余数的符号与被除数相同。先检查当前 PC 下除数能否为零，不能排除时返回 `UNKNOWN`。测试也覆盖了 `Integer.MIN_VALUE / -1` 的溢出情况。

具体语义参见 [JVM 指令集](https://docs.oracle.com/javase/specs/jvms/se21/html/jvms-6.html)及 [SMT-LIB 的 FixedSizeBitVectors](https://smt-lib.org/theories-FixedSizeBitVectors.shtml)。

### 2.4 State merging 与循环

**让汇合后的代码只分析一次。** 例如 `if (x > 0) y = 1; else y = 2;`，两个分支到达同一指令后，用 `ite(x0 > 0, 1, 2)` 表示 `y`。`ite` 是 if-then-else 的缩写。一般地，用 `PC₁ ∨ PC₂` 合并到达条件，对不同的变量值与栈元素使用 `ite(PC₁, v₁, v₂)`。两条路径的输入集合互斥，因此代入具体输入后仍能选中唯一的值。[Trace](src/main/java/javadiff/Trace.java) 保留相同的选择条件，得到 model 后只输出实际选中的分支。

执行器按「已经过的 back edge 数、指令编号」排序。跳回当前或更早指令时，前一个计数加一。这样每条边都会走向排序更靠后的位置，同一位置的前驱可以先汇合再执行。对于 `if (c) count += d` 这样的累计操作，还把公共部分提出来，写成 `count + ite(c, d, 0)`，减少后续表达式的重复。

**能推导出口值时使用 loop summary。** [CounterLoop](src/main/java/javadiff/CounterLoop.java) 只识别有严格大小比较、界限不变、计数器按固定步长向界限靠近、循环体只含 `IINC` 的形式。以递增循环为例，当 `i < end` 且步长 `s > 0` 时，令 `d = end - i`。循环执行次数为

```text
n = 0                           当 i >= end
n = 1 + floor((d - 1) / s)      当 i < end
```

此时 `d` 可能大于 Java 的正整数上界，所以用 unsigned 32-bit 除法。采用 `d - 1` 的写法避免计算 `d + s - 1` 时再次溢出。最后一次增加最多越过界限 `s - 1`。若 Z3 不能排除这一步使计数器溢出的可能，就放弃该 summary。递减循环对称处理。满足条件时，经过 `n` 步后，每条 `v += k` 的效果正好是 `v + n × k`，仍取低 32 位。这样 `while (x < 10) x++` 在完整整数范围上都能直接得到 `max(x, 10)`，无需展开数十亿次。

**其他循环使用 bounded loop unrolling。** 默认每次调用的每条路径允许 32 次 back edge。只有仍然可行的路径需要第 33 次跳回时，才记录截断。已覆盖路径依旧可以给出反例。没有反例且有截断时，必须返回 `UNKNOWN`。这个边界能通过 `--max-unroll` 调整。

### 2.5 两个版本怎样一起求解

到达 `IRETURN` 时，记录 `(PC, R, trace)`，其中 `R` 是栈顶的返回表达式。对旧路径 `i` 和新路径 `j`，要检查的差异公式是

```text
D(x) ∧ PC_old_i(x) ∧ PC_new_j(x) ∧ (R_old_i(x) ≠ R_new_j(x))
```

[Analysis](src/main/java/javadiff/Analysis.java) 用一个逻辑等价的合并公式，避免为每个组合分别启动一次求解。每个版本用 `C = PC₁ ∨ … ∨ PCₖ` 表示已覆盖输入，用嵌套的 `ite` 选出对应返回值 `R`。输入范围 `D` 在同一个 solver 中只加入一次。差异查询为

```text
D ∧ C_old ∧ C_new ∧ (R_old ≠ R_new)
```

对于已覆盖的任一输入，条件跳转的两个方向互斥且穷尽，合并时又保留了原来的选择条件。因此每边的 `R` 都是该输入实际路径上的返回值。合并公式恰好等价于所有路径对的差异公式取或。

- `SAT` 给出一组满足公式的值，即 model。用 `model.eval(expr, true)` 补全参数，将低 32 位转回 Java `int`，再检查范围和实际返回值。
- `UNSAT` 排除了已覆盖部分的差异。若没有触发任何限制，还要检查 `D ∧ ¬(C_old ∧ C_new)`，确认这个“是否遗漏了输入”的问题同样得到 `UNSAT`，才报告一致。
- 求解返回 `UNKNOWN`、超时或遇到不能解释的指令时，记录原因，禁止据此报告一致。

### 2.6 JVM replay 和回归测试

[Replay](src/main/java/javadiff/Replay.java) 启动子 JVM。两版各用自己的 `URLClassLoader`，避免同名类和同名辅助方法互相覆盖。子进程使用同一组参数依次反射调用两版，结果写到临时文件，目标类的控制台输出不会混入返回值。

只有两次调用都正常返回、实际值与各自预测相同且彼此不同，才确认反例。超时就终止子 JVM。异常、超时或预测不符均保留诊断，不生成测试。比较结束后关闭 class loader 和 Z3 context，删除临时文件。[Regression](src/main/java/javadiff/Regression.java) 将旧版实际值写成断言常量，生成的测试只调用新方法。[Main](src/main/java/javadiff/Main.java) 负责 CLI、JSON 和重复运行时的输出清理。

### 2.7 课程方法、第三方依赖与新增工作

课程第 7–8 讲的过程间分析、函数 summary，第 13 讲的 SMT 和第 14 讲的 Symbolic Execution 对应这里的调用处理、精确整数编码、分支可行性检查和循环处理。课程实验 B1 的 `pku.SymbolicExecutor` 提供了分支复制、静态调用和增量求解的思路。Gradle Wrapper 9.7.1 来自课程 `sa-labs` 的 Tai-e 工程，保留发行包校验值，调整了网络超时和重试。Z3 沿用该工程按平台选择依赖包的方式。

JavaDiff 的分析代码独立实现。比较两个入口只需要相关方法的指令，所以直接用 ASM 读取 bytecode，省去建立整个程序类层次的开销。代价是自行实现指令对 JVM 栈和局部变量的影响。双版本共享输入、state merging、loop summary、合并差异查询、覆盖检查、回放和测试生成都是项目新增的功能。无需 `Benchmark.reach`，也没有 B1 的 ±10000 输入限制。

[构建脚本](build.gradle)使用 Java 17 编译目标，固定 ASM 9.8、[Z3](https://github.com/Z3Prover/z3) 4.15.4 的 [Java bindings 和 native libraries](https://repo.maven.apache.org/maven2/org/sosy-lab/javasmt-solver-z3/4.15.4/)、[Gson](https://github.com/google/gson) 2.13.1 及 [JUnit 5.12.2](https://docs.junit.org/5.12.2/user-guide/)。Gson 写出 JSON，JUnit Platform Console 1.12.2 用来独立运行测试。

## 3. 从边界条件到实际库代码

### 3.1 满 100 元免运费

[Shipping.java](examples/demo/Shipping.java) 同时提供旧规则、一次门槛改动和一次等价重写。

```java
package demo;

public class Shipping {
    public static int feeOld(int x) {
        if (x >= 100) return 0;
        return 8;
    }

    public static int feeNew(int x) {
        if (x > 100) return 0;
        return 8;
    }

    public static int feeRewrite(int x) {
        if (x < 100) return 8;
        return 0;
    }
}
```

在仓库根目录运行以下 PowerShell 命令。

```powershell
.\gradlew.bat demo
.\build\install\javadiff\bin\javadiff.bat --classes "build/demo" --old "demo.Shipping#feeOld" --new "demo.Shipping#feeNew" --arity 1 --min 0 --max 200 --timeout-ms 10000 --out "build/diff"
```

本次运行输出如下。命令行的 10000 ms 预算与第 4 节对照实验的 2000 ms 预算分别设置。

```text
DIFFERENT
demo.Shipping#feeOld vs demo.Shipping#feeNew | 1 int(s) in [0,200]
input=[100] old=0 new=8
old: line 5 @4 IF_ICMPLT fall-through -> line 5 @6 IRETURN
new: line 10 @4 IF_ICMPLE jump -> line 11 @10 IRETURN
test: build\diff\JavaDiffRegressionTest.java
paths=2/2 pairs=4 diffQueries=1 solverCalls=5 confirmed=1/1 elapsed=556ms
```

两边各有两条路径。下表是一次差异查询所覆盖的四种组合。

| 旧路径 | 新路径 | 为什么能或不能产生差异 |
|---|---|---|
| `x < 100`，返回 8 | `x <= 100`，返回 8 | 值相同 |
| `x < 100`，返回 8 | `x > 100`，返回 0 | 两个条件互斥 |
| `x >= 100`，返回 0 | `x <= 100`，返回 8 | 唯一解为 `x = 100` |
| `x >= 100`，返回 0 | `x > 100`，返回 0 | 值相同 |

旧版第 5 行在 `x < 100` 时跳到收费分支，输入 100 时走 `fall-through`。新版第 10 行在 `x <= 100` 时跳转，因而返回 8。`@4` 是 ASM 指令表从 0 开始的索引，包含 label 和行号节点，读取时跳过 stack map frame。没有行号时，轨迹用方法签名和索引定位。

生成的完整测试如下。

```java
// Generated by JavaDiff
package demo;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class JavaDiffRegressionTest {
    @org.junit.jupiter.api.Test
    void preservesOldReturnValue() {
        assertEquals(0, demo.Shipping.feeNew(100));
    }
}
```

按 [README](README.md) 编译运行，JUnit 报告 `expected: <0> but was: <8>`。恢复旧逻辑后，同一份已编译测试通过。若改为比较 `feeOld` 和 `feeRewrite`，则在整个 `int` 范围内返回值一致。

### 3.2 三个来自开源库的场景

[LibraryCases.java](examples/demo/LibraryCases.java) 保留了影响结果的条件和循环，去掉了对象配置、异常构造和外部依赖。下列差异均为实验主动引入，不能据此认定原项目存在相应缺陷。

**OpenJDK 的区间检查。** [JDK 21 的 `Preconditions.checkFromIndexSize`](https://raw.githubusercontent.com/openjdk/jdk/jdk-21%2B35/src/java.base/share/classes/jdk/internal/util/Preconditions.java) 检查一段连续区间是否越界。这里用 1 和 0 表示接受和拒绝。排除负数后，比较以下两种写法。

```java
return size <= length - offset ? 1 : 0;  // validSlice
return offset + size <= length ? 1 : 0;  // addFirst
```

当 `offset = length = Integer.MAX_VALUE`、`size = 1`，可用空间为 0，旧版拒绝。新版先加得到 `Integer.MIN_VALUE`，反而接受。等价改写 `checkEnd` 在相加后同时检查 `end >= offset` 和 `end <= length`，第一项可以识别这个溢出。

**Netty 的缓冲区扩容。** [Netty 4.1.42.Final 的 `calculateNewCapacity`](https://raw.githubusercontent.com/netty/netty/netty-4.1.42.Final/buffer/src/main/java/io/netty/buffer/AbstractByteBufAllocator.java) 在小容量分支中从 64 开始翻倍。实验只保留低于 4 MiB 的策略，超出这一子集或参数无效时返回 −1。把循环条件从 `<` 改成 `<=` 后，JavaDiff 实测找到 `required = 64`、`limit = 194`。

```java
int bytes = 64;
while (bytes < required) bytes <<= 1;
return Math.min(bytes, limit);
```

旧版在第一次判断时退出，返回 64。新版多执行一次左移，返回 128。如果上限刚好是 64，这个差异会被 `Math.min` 隐藏。把判断和上限放在一起分析，才能得到可观察的反例。另一个版本先判断是否需要扩容，再执行 `do-while`，在评测范围内与旧版一致。

**Spring 的重试间隔。** [Spring Framework 6.2.8 的 `ExponentialBackOff`](https://raw.githubusercontent.com/spring-projects/spring-framework/v6.2.8/spring-core/src/main/java/org/springframework/util/backoff/ExponentialBackOff.java) 同时考虑最大重试次数和等待间隔上限。这里固定初值 100 ms、倍数 2、上限 1500 ms、最多重试 6 次，将对象状态改写成从 0 开始的重试编号。私有方法 `backoff` 用 `for` 循环计算等待时间。

| 编号 | 0 | 1 | 2 | 3 | 4 | 5 | 6 |
|---|---:|---:|---:|---:|---:|---:|---:|
| `retryDelay` | 100 | 200 | 400 | 800 | 1500 | 1500 | −1 |
| `extraRetry` | 100 | 200 | 400 | 800 | 1500 | 1500 | 1500 |

把 `attempt >= 6` 改成 `attempt > 6` 会放行第七次重试。另一种重写 `stopAtCap` 在下一次翻倍必然达到上限时就返回 1500。它的执行路径不同，但返回值保持一致。

### 3.3 两次构建中的同名方法

同一仓库的两个版本通常不会为了测试更改类名。[旧版](versions/old/Pricing.java)和[新版](versions/new/Pricing.java)都提供 `store.Pricing#quote`，只有私有方法 `centsPerUnit` 的 `case 20` 从 3 改为 4。在 [README](README.md) 的双目录示例中，实际输出包含

```text
input=[32, 20] old=96 new=128
```

两条轨迹都经过 `INVOKESTATIC store.Pricing#centsPerUnit` 和 `LOOKUPSWITCH case 20`。这次变化发生在同一条路径的计算结果上，单看分支覆盖率发现不了它。

## 4. 实验与分析

### 4.1 数据来源和 ground truth

[实验清单](evaluation/cases.csv)包含 15 个基础方法。每组有一个预期行为不同的改动 D 和一个预期在指定范围内一致的重写 E。01–05 由[验收题](AGENTS.md)改编，06–10 和 14–15 为自编，11–13 改编自第 3.2 节的开源代码。具体实现见 [Shipping](examples/demo/Shipping.java)、[Rules](examples/demo/Rules.java) 和 [LibraryCases](examples/demo/LibraryCases.java)。这些改动都不是真实历史补丁。

对适合穷举的 8 组，直接在 JVM 上遍历所有参数组合，独立计算真值。表中分数表示返回值不同的组合数占总组合数的比例，这 8 组的 E 均为 0 个差异。其余 7 组用预先给定的输入实际验证 D，用代数推导或循环不变式判断 E。“全域”表示每个参数均取整个 Java `int` 范围。

| 组和基础方法 | 每个参数的范围 | D 版本与依据 | E 版本与依据 |
|---|---|---|---|
| 01 运费 `feeOld` | [0,200] | `feeNew` 只改变 100，1/201 | `feeRewrite` 交换互补分支 |
| 02 区间 `inRange` | [0,200] | `exclusive` 排除上界，201/40401 | `renamed` 仅替换参数名 |
| 03 最大值 `maximum` | 全域 | `wrongMax(2,1,3)` 将 3 变为 1 | `runningMax` 两次更新后分别保存前两个、前三个数的最大值，包括相等情形 |
| 04 递增 `grows` | 全域 | `always(2147483647)` 将 0 变为 1 | `hasRoom` 排除唯一会在加一时越过有符号上界的值 |
| 05 取负 `negate` | 全域 | `saturate(-2147483648)` 将最小值变为最大值 | `subtract` 的 `0 - x` 与 `-x` 在模 2³² 下相同 |
| 06 限幅 `clamp` | [-32,32] | `wider` 将上限改为 21，12/65 | `clipped` 先限制上界再限制下界 |
| 07 越界告警 `outside` | [-20,20] | `earlier` 在 7 提前告警，1/41 | `inside` 改为判断是否在区间内并交换返回值 |
| 08 库存 `stock` | [0,60] | `shortage` 缺货时改为 −1，1830/3721 | `balance` 将负库存置零，该范围内减法无溢出 |
| 09 封顶入账 `credit` | 全域 | `movedTerm(2147483647,1,10)` 将最小值变为 10 | `capped` 交换加数，模加法结果相同，依然取这个结果和上限中的较小值 |
| 10 转账 `transfer` | 全域 | `positiveOnly(-1,-1)` 将 0 变为 12 | `byDifference` 利用两数相减后低 32 位为零，当且仅当两个 `int` 相等 |
| 11 区间检查 `validSlice` | 全域 | `addFirst(2147483647,1,2147483647)` 将 0 变为 1 | `checkEnd` 在排除负参数后，两个非负数相加溢出必为负数，必定小于起点 |
| 12 扩容 `capacity` | [0,1024] | `growOnEqual` 在部分 2 的幂处多扩一次，3136/1050625 | `growIfNeeded` 用入口判断保留零次循环的情况 |
| 13 重试 `retryDelay` | [-2,10] | `extraRetry` 在编号 6 多重试一次，1/13 | `stopAtCap` 提前返回上限 |
| 14 停车费 `parkingFee` | [0,1000000] | `higherRate(1,0)` 将 3 变为 4 | `directFee` 用乘法代替累加。经过 `k` 分钟，金额为 `初值 + 3k`，归纳到总分钟数即可 |
| 15 开关计数 `activeFlags` | [0,65535] | `skipTopBit` 漏掉最高位，32768/65536 | `countBits` 将各位右移后与 1 做按位与，再求和 |

输入范围直接决定结论。08E 在 [0,60] 内一致。如果改用 `count = Integer.MIN_VALUE`、`sold = 1`，旧版先判断缺货并返回 0，重写版先减法，溢出后得到 2147483647。小范围穷举的结论不能直接推广到全域。

### 4.2 复现与统计口径

实测环境为 Windows 11 x64（构建 26300）、Intel Core i9-14900HX、Oracle JDK 21.0.12.1、Gradle 9.7.1 和 Z3 4.15.4。以下命令在仓库根目录复现。

```powershell
.\gradlew.bat experiment
```

[实验程序](src/test/java/javadiff/Experiment.java)按清单顺序在一个 Java 进程内运行。每对方法的两种策略都有 **2000 ms**。对照使用相同的方法和输入范围，首次找到差异就结束该次搜索。

- JavaDiff 从创建分析对象到释放 Z3 context 计时，包括方法校验、路径探索、求解和子 JVM 回放。每次求解和回放使用剩余时间。CLI 启动、写文件、独立核对和 JUnit 验证不计入。第 3 节单独启动 CLI 的耗时和这里的批量运行耗时会有差别。
- 随机对照采用 **random differential testing**。先解析两侧的 `MethodHandle`，每对重新用种子 `20261213` 初始化 `SplittableRandom`。每个参数通过 `nextLong(min, (long)max + 1)` 独立均匀、有放回地抽取，转为 `int` 后直接调用两个方法。抽样和两次调用计入预算。找到差异记 `FOUND`，到时仍未找到记 `NOT_FOUND`，后者不能证明一致。
- 两种方法都用 `System.nanoTime()` 计时，向下取整到毫秒，0 表示小于 1 ms。固定种子使抽样顺序可复现，实际样本数会随机器速度变化。

[逐例原始结果](evaluation/results.csv)通过 `id` 和清单关联。重跑时新文件写在 `build/experiment/`，不会覆盖仓库里的记录。

| 字段 | 含义 |
|---|---|
| `oldPaths`、`newPaths` | 两个入口到达 `IRETURN` 时记录的返回状态数。合并后一个状态可以代表多条具体路径 |
| `pairs`、`diffQueries` | 合并公式涵盖的返回状态组合数，以及实际发出的差异查询数。前者为两侧状态数之积，后者通常为 1 |
| `solverCalls` | 全部 SMT 检查次数，包括分支、除零风险、循环溢出风险、差异和最终覆盖检查 |
| `merges`、`loopSummaries`、`calls` | 分析时执行的状态合并、精确循环 summary 和静态调用处理次数 |
| `candidates`、`confirmed`、`replayed`、`regression` | SAT 候选数、首次确认数、第二次独立回放结果、生成测试验证结果 |
| `random`、`samples`、`randomMs`、`randomInput` | 随机对照结果、样本数、耗时和命中输入。`issue` 用来保存未完成或验证失败的原因 |

### 4.3 实测结果

| 指标 | JavaDiff | 随机测试 |
|---|---:|---:|
| 已知差异检出 | 15/15 | 12/15 |
| 等价样例误报 | 0/15 | 0/15 |
| 首次 JVM 确认 / 候选 | 15/15 | 直接执行 |
| 独立重放成功 | 15/15 | — |
| 生成测试验证成功 | 15/15 | — |
| 30 对合计耗时 | 5817 ms | 36003 ms |

JavaDiff 共得到 `DIFFERENT` 15 对、`EQUIVALENT_IN_DOMAIN` 15 对、`UNKNOWN` 0 对、`ERROR` 0 对。所有 30 对均计入统计，没有未完成或验证失败的样例。随机对照为 `FOUND` 12 对、`NOT_FOUND` 18 对，后者中有 3 个已知差异。

下表的返回值来自实际找到的反例，可能与预先指定的反例不同。全部 E 均通过 JavaDiff 的一致性检查。随机测试在 15 个 E 上都用满时间且未发现差异。

| 组 | D 耗时 / ms | E 耗时 / ms | D 的旧值 → 新值 | 随机测试在 D 上的表现 |
|---|---:|---:|---|---|
| 01 | 703 | 27 | 0 → 8 | 第 235 次命中 |
| 02 | 296 | 28 | 1 → 0 | 第 140 次命中 |
| 03 | 289 | 108 | 15668224 → 15352833 | 第 3 次命中 |
| 04 | 300 | 32 | 0 → 1 | 35,732,040 次未命中 |
| 05 | 264 | 23 | -2147483648 → 2147483647 | 35,637,640 次未命中 |
| 06 | 275 | 31 | 20 → 21 | 第 4 次命中 |
| 07 | 278 | 24 | 0 → 2 | 第 44 次命中 |
| 08 | 274 | 28 | 0 → -1 | 第 3 次命中 |
| 09 | 281 | 31 | 471860733 → 1073743104 | 第 5 次命中 |
| 10 | 276 | 25 | 0 → 12 | 33,853,258 次未命中 |
| 11 | 295 | 407 | 0 → 1 | 第 24 次命中 |
| 12 | 314 | 70 | 64 → 128 | 第 46 次命中 |
| 13 | 324 | 65 | -1 → 1500 | 第 19 次命中 |
| 14 | 271 | 44 | 1902852 → 2378565 | 第 1 次命中 |
| 15 | 348 | 86 | 1 → 0 | 第 2 次命中 |

### 4.4 结果说明了什么

**随机测试为什么漏了三例？** 04D 与 05D 各只有一个触发值，单次均匀抽样的命中率为 1/2³²。10D 要求两个整数相等且非正，单次命中率为 (2³¹+1)/2⁶⁴。即使采样数千万次也容易漏掉。Z3 可以直接约束这些极值或相等关系。

**合并减少了哪些工作？** 30 对样例合计记录旧版 56 个、新版 52 个返回状态，逐对相乘再求和得到 141 个组合。程序用 30 次差异查询覆盖了这些组合，连同可行性和覆盖检查在内共调用 solver 557 次。15E 的每个 bit 都有两种取值，16 个判断对应 65536 种分支序列。旧方法在循环中做了 16 次 state merging，最后只需和新版各取一个返回状态比较。14E 的循环最多需要一百万次迭代，一次 loop summary 就能表达最终金额。

**时间主要花在哪里？** 12 个随机命中的样例都在 2 ms 左右或更短时间内结束，说明容易触发的改动适合直接测试。随机测试的合计时间主要来自其余 18 对用完预算。JavaDiff 在 D 和 E 上的中位耗时分别为 289 ms 和 31 ms。D 多了一次子 JVM 启动和回放。E 中最慢的是 11E，用了 407 ms，说明即使路径少，证明两种含溢出检查的算术写法等价也可能较费时。单次测量和这组受控改动不足以推出某种方法在一般软件上的速度或检出率。

**如何验收生成测试？** [测试辅助程序](src/test/java/javadiff/TestSupport.java) 在隔离目录只保留新版入口及其私有辅助方法，编译生成的 Java 测试，用 JUnit Console 核对失败退出码和具体的期望值、实际值。随后把旧逻辑恢复到同名入口，原封不动地重跑已编译的测试并要求恰有一条通过。JUnit 运行时的 classpath 不含分析器、Z3 或旧版入口。

## 5. 验收、局限与改进

`.\gradlew.bat clean test` 共运行 68 个测试实例，失败、错误和跳过均为 0。[命令行测试](src/test/java/javadiff/CliTest.java)启动实际发布脚本，覆盖 T01、T02、T06、T11–T13。[核心测试](src/test/java/javadiff/AnalysisTest.java)覆盖其余验收题、30 对评测样例和无调试信息的类。[扩展测试](src/test/java/javadiff/ExtensionTest.java)检查静态调用、递归上限、两个独立版本、合并后逐位还原的轨迹，以及计数器溢出时是否放弃 summary。除可控故障注入外，还用实际阻塞和抛异常的类初始化代码验证了回放失败的处理。

### 5.1 同一对方法怎样得到 UNKNOWN 和一致两种结果

第 3 节的重试例子有循环、辅助调用和提前返回。将两种等价写法放在相同输入范围内，故意把展开次数限制为 2。

```powershell
.\build\install\javadiff\bin\javadiff.bat --classes "build/demo" --old "demo.LibraryCases#retryDelay" --new "demo.LibraryCases#stopAtCap" --arity 1 --min -2 --max 10 --max-unroll 2 --out "build/retry-limit"
```

实际输出为

```text
UNKNOWN: back edge limit 2 at demo.LibraryCases#backoff(I)I @8, demo.LibraryCases#stopAtCap(I)I @14
demo.LibraryCases#retryDelay vs demo.LibraryCases#stopAtCap | 1 int(s) in [-2,10]
paths=2/4 pairs=8 diffQueries=1 solverCalls=27 confirmed=0/0 elapsed=248ms
merges=2 loopSummaries=0 calls=4
```

编号 3 的重试已经需要三次翻倍，预算为 2 时没有覆盖它。尽管检查完了已知的 8 个组合，也不能判为一致。把命令中的 `--max-unroll 2` 去掉，保留其余输入，默认上限为 32。这时得到 `EQUIVALENT_IN_DOMAIN`，覆盖 12 个组合。这个人为降低上限的检查独立于第 4 节的 30 对评测。

### 5.2 尚未覆盖的情况

- **循环和递归。** 只有第 2.4 节说明的循环能直接计算出口状态。循环体中有复杂条件、变量步长或可变上界时仍依赖展开。静态调用最多深入 8 层，每次方法调用最多记录 4096 个返回状态，整次比较最多处理 200000 个 ASM 节点。下一步可用区间分析推导循环不变量，再让 Z3 验证候选 summary 的入口、保持和退出条件。
- **堆和异常。** 当前没有建模数组、对象、字段读写、并发、浮点和异常处理。若要比较局部数组，可以引入 SMT Array Theory 的 `select`、`store`，同时证明索引始终在界内。若异常也是关注的行为，则还需要明确比较异常类型和触发条件。
- **适用场景。** 效果最容易解释的是计费、权限位、重试和容量选择这类无副作用整数规则。对于数据库、网络请求或外部状态主导的代码，可先把要审查的计算提取成独立方法。工具提供可复现的行为变化证据，业务意图仍需由代码所有者核实。
