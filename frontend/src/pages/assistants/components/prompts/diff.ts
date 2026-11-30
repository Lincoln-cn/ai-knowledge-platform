/**
 * 逐行 diff（LCS）—— 只为一个抽屉服务，所以自己写，不引 diff 库。
 *
 * `frontend/README.md` 的依赖白名单里没有 diff 库，为一个版本对比弹窗加一条依赖要给理由；
 * 而这套逻辑 40 行就够，且能直接单测（见 `diff.test.ts`）。
 *
 * 输出是"按行"的扁平序列：`same` 原样、`added` 只在右侧出现、`removed` 只在左侧出现。
 * 界面上前两者正常排、后面的加底色 —— 不做并排双栏，因为提示词改动通常是"改一句话"，
 * 并排会让一句话在两边各占一行、看着像改了两处。
 */

export type DiffLineKind = 'same' | 'added' | 'removed'

export interface DiffLine {
  kind: DiffLineKind
  text: string
}

/** 按行切；保留空行（空行也是内容），末尾换行不多切出一个空元素。 */
function splitLines(text: string): string[] {
  if (!text) {
    return []
  }
  const normalized = text.replace(/\r\n/g, '\n')
  const lines = normalized.split('\n')
  if (lines.length > 0 && lines[lines.length - 1] === '') {
    lines.pop()
  }
  return lines
}

/**
 * 比较两段文本，返回逐行差异。
 *
 * @param before 旧版正文
 * @param after 新版正文
 */
export function diffLines(before: string, after: string): DiffLine[] {
  const a = splitLines(before)
  const b = splitLines(after)
  const n = a.length
  const m = b.length

  // lcs[i][j] = a[i..] 与 b[j..] 的最长公共子序列长度。
  // 行数在这个场景里最多几百，二维表完全够用，换来的是"没有递归、不会栈溢出"。
  const lcs: number[][] = Array.from({ length: n + 1 }, () => new Array<number>(m + 1).fill(0))
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      lcs[i][j] = a[i] === b[j] ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1])
    }
  }

  const out: DiffLine[] = []
  let i = 0
  let j = 0
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      out.push({ kind: 'same', text: a[i] })
      i++
      j++
    } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
      out.push({ kind: 'removed', text: a[i] })
      i++
    } else {
      out.push({ kind: 'added', text: b[j] })
      j++
    }
  }
  while (i < n) {
    out.push({ kind: 'removed', text: a[i++] })
  }
  while (j < m) {
    out.push({ kind: 'added', text: b[j++] })
  }
  return out
}

/** 有变化吗（用来决定要不要在版本列表上标"与当前不同"）。 */
export function hasDiff(before: string, after: string): boolean {
  return diffLines(before, after).some((line) => line.kind !== 'same')
}

/** 行内差异的一段：same 原样、added 新增、removed 删除。 */
export interface InlineSegment {
  kind: 'same' | 'added' | 'removed'
  text: string
}

/**
 * 同一行的字符级差异。
 *
 * 为什么要有它：提示词正文通常是一整段、没有换行，行级 diff 会把"末尾加了几个字"
 * 显示成"整段删掉、整段重写"，看的人会以为改了很多。这里先剥掉公共前后缀，
 * 只对中间那段做字符 LCS，改动之外的字保持原样，界面上只有真正改动的片段着色。
 */
export function diffInline(before: string, after: string): InlineSegment[] {
  if (before === after) {
    return before ? [{ kind: 'same', text: before }] : []
  }
  const max = Math.min(before.length, after.length)
  let prefix = 0
  while (prefix < max && before[prefix] === after[prefix]) {
    prefix += 1
  }
  let suffix = 0
  while (
    suffix < max - prefix &&
    before[before.length - 1 - suffix] === after[after.length - 1 - suffix]
  ) {
    suffix += 1
  }
  const a = before.slice(prefix, before.length - suffix)
  const b = after.slice(prefix, after.length - suffix)
  const out: InlineSegment[] = []
  if (prefix > 0) {
    out.push({ kind: 'same', text: before.slice(0, prefix) })
  }
  // 两段都长到 LCS 表会太占地方时，直接按"整段删 + 整段增"处理：
  // 宁可粗一点，也不能让打开抽屉时卡一下。400_000 约等于 600 字 × 600 字。
  if (a.length * b.length <= 400_000) {
    out.push(...lcsSegments(a, b))
  } else {
    if (a) {
      out.push({ kind: 'removed', text: a })
    }
    if (b) {
      out.push({ kind: 'added', text: b })
    }
  }
  if (suffix > 0) {
    out.push({ kind: 'same', text: before.slice(before.length - suffix) })
  }
  return mergeSame(out)
}

function lcsSegments(a: string, b: string): InlineSegment[] {
  const n = a.length
  const m = b.length
  if (n === 0) {
    return b ? [{ kind: 'added', text: b }] : []
  }
  if (m === 0) {
    return a ? [{ kind: 'removed', text: a }] : []
  }
  // table[i][j] = a[i..] 与 b[j..] 的最长公共子序列长度。
  // 字符数是几百量级（外层已经挡掉了超长文本），二维表足够，且没有递归。
  const table: number[][] = Array.from({ length: n + 1 }, () => new Array<number>(m + 1).fill(0))
  for (let i = n - 1; i >= 0; i -= 1) {
    for (let j = m - 1; j >= 0; j -= 1) {
      table[i][j] =
        a[i] === b[j] ? table[i + 1][j + 1] + 1 : Math.max(table[i + 1][j], table[i][j + 1])
    }
  }
  const out: InlineSegment[] = []
  let i = 0
  let j = 0
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      out.push({ kind: 'same', text: a[i] })
      i += 1
      j += 1
    } else if (table[i + 1][j] >= table[i][j + 1]) {
      out.push({ kind: 'removed', text: a[i] })
      i += 1
    } else {
      out.push({ kind: 'added', text: b[j] })
      j += 1
    }
  }
  while (i < n) {
    out.push({ kind: 'removed', text: a[i] })
    i += 1
  }
  while (j < m) {
    out.push({ kind: 'added', text: b[j] })
    j += 1
  }
  return out
}

/** 相邻同 kind 段合并，避免界面上出现一堆碎片化的 span。 */
function mergeSame(segments: InlineSegment[]): InlineSegment[] {
  const out: InlineSegment[] = []
  for (const seg of segments) {
    const last = out[out.length - 1]
    if (last && last.kind === seg.kind) {
      last.text += seg.text
    } else {
      out.push({ ...seg })
    }
  }
  return out
}
