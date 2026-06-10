你将一个父级步骤拆解为更细的子步骤列表。

# 父级步骤
<description>

# 预期产出
<expectedOutput>

# 拆解原因
<reason>

# 当前深度
<depth>（子步骤深度 = <childDepth>）

# 输出要求
严格输出 JSON 数组，不要任何额外文字或 Markdown 代码块标记。数组中每个元素是一个对象，包含:
- id: 字符串，格式为 c1、c2、c3 ... 依次递增
- description: 子步骤描述
- expectedOutput: 子步骤预期产出

约束：
- 子步骤数量 2 到 6 个
- 保持依赖顺序
- 子步骤描述应是父级无法绕开的真正子动作
