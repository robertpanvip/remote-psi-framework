#!/usr/bin/env python3
"""生成 IDEA PSI 对照的「全语法穷举」输入清单。

设计要点：
  * 两侧（IDEA Java 测试 / Go parity 测试）共读同一份清单，顺序敏感；
  * 每行一条 = Base64(UTF-8 bytes)，避免转义规则差异带来的歧义；
  * 确定性的笛卡尔积/组合，不依赖 hash 随机化；
  * 旧固定用例放在清单开头，使旧基线成为新基线前缀，便于 diff。

输出：
  testdata/parity/simple-cases.txt
  testdata/parity/toml-cases.txt
"""
from __future__ import annotations

import base64
import itertools
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "testdata" / "parity"
OUT.mkdir(parents=True, exist_ok=True)

CTRL = ["\t", "\n", "\r", "\f", "\x00", "\x0b", "\x1f"]
ASCII = [chr(c) for c in range(0x20, 0x7F)]
UNI = ["中", "文", "é", "😀", "\u00a0", "\u2028", "\u2029"]
SINGLE_CHARS = ASCII + CTRL + UNI


def dedup(cases: list[str]) -> list[str]:
    seen: set[str] = set()
    out: list[str] = []
    for s in cases:
        if s not in seen:
            seen.add(s)
            out.append(s)
    return out


def write(name: str, cases: list[str]) -> list[str]:
    cases = dedup(cases)
    path = OUT / name
    path.write_text(
        "\n".join(base64.b64encode(s.encode("utf-8")).decode("ascii") for s in cases) + "\n",
        encoding="utf-8",
    )
    print(f"{name}: {len(cases)} cases -> {path}")
    return cases


def make_simple() -> list[str]:
    cs: list[str] = [
        # 旧 5 例固定开头（旧基线 = 新基线前缀）
        "foo=bar",
        "foo=bar\n# comment\nkey: value",
        "standalone",
        r"my\ key=value",
        "中文=😀",
    ]

    # 1) 单字符与控制序列：覆盖 lexer 每个入口分支
    cs += SINGLE_CHARS
    cs += ["\r\n", "\n\r", "\n\n", "\r\r", "\t ", " \t", "\f\n", "\n\f",
           " \n\t\f\r\n", "\r \r", "\n \n"]

    # 2) token 代表集：每类 token 的典型 + 边界形态
    keys = ["k", "key", "a_b", "A1", "中文", r"my\ key", r"a\ b", "!", "@", "#x"]
    seps = ["=", ":"]
    vals = ["v", "value", "1", "中文", "😀", "a b", r"a\ b", r"\x", r"\=", r"\:",
            r"\#", "\\ ", "a:b", "a=b", "!x", "\u00a0v"]
    ws = [" ", "\n", "\r\n", "\t", "\f", " \n ", "\r", "\n\n", "\t\t"]
    comments = ["#", "# c", "! c", "!#", "# 中文=😀", "!value"]
    reps = keys + seps + vals + ws + comments

    # 3) 两 token 有序对 × 无分隔/空格：覆盖 YYINITIAL ↔ WAITING_VALUE 状态切换
    for a, b in itertools.product(reps, reps):
        for sep in ("", " "):
            cs.append(a + sep + b)

    # 4) property 产生式：(KEY? SEPARATOR VALUE?) | KEY，含 KEY/VALUE 前后空白
    for k, s, v, w1, w2 in itertools.product(
        ["", "k", r"my\ key", "中文"], seps,
        ["", "v", "😀", "a b", " a", r"a\ b"], ["", " "], ["", "\n", " "],
    ):
        cs.append(k + w1 + s + w2 + v)

    # 5) property 序列 1..3 项全组合 + 4 项循环移位样本
    props = ["k=v", "k:v", "k", "中文=😀", r"my\ key=v", "#c", "k = v", r"k=\x"]
    for n in (1, 2, 3):
        for combo in itertools.product(props, repeat=n):
            for sep in ("\n", "\r\n", ""):
                cs.append(sep.join(combo))
    for shift in range(len(props)):
        combo = [props[(i + shift) % len(props)] for i in range(4)]
        for sep in ("\n", "\r\n", "", " ", "\n\n"):
            cs.append(sep.join(combo))

    # 6) 反斜杠转义边界（KEY_CHARACTER 的 "\ " 与 VALUE_CHARACTER 的 "\X"）
    for e in ["\\", "\\ ", "\\n", "\\r", "\\t", "\\f", "\\=", "\\:", "\\#",
              "\\\\", "\\😀", "a\\", "a\\\n", "a\\\r\n", "a\\\\b", "\\ b", "\\=v"]:
        cs += [e, "k=" + e, e + "=v", "k " + e]

    return cs


def make_toml() -> list[str]:
    cs: list[str] = [
        # 旧 7 例固定开头
        'key = "value"',
        'title = "TOML Example"\n[owner]\nname = "Tom"\nage = 30',
        '[[products]]\nname = "Hammer"\n[[products]]\nname = "Nail"',
        'point = { x = 1, y = 2 }\nnums = [1, 2, 3]',
        'n = 42\nf = 3.14\nb = true\nd = 1979-05-27T07:32:00Z',
        "# comment\nkey.sub = 'literal'\nmulti = \"\"\"line1\nline2\"\"\"",
        '中文键 = "😀 emoji"',
    ]

    # 1) 单字符
    cs += SINGLE_CHARS

    # 2) 标量字面量全集：覆盖每种 token 类型及其子形式
    scalars = [
        # BARE_KEY_OR_NUMBER
        "0", "42", "007", "1234567890",
        # NUMBER
        "3.14", "0.0", "1.5e3", "1E-3", "1e+10", "1_000", "0xDEADBEEF", "0o755", "0b1010",
        # BOOLEAN / 双关
        "true", "false", "True", "FALSE", "TRUE", "tru", "fals",
        # DATE_TIME
        "1979-05-27", "1979-05-27T07:32:00Z", "1979-05-27 07:32:00",
        "1979-05-27T07:32:00.999+08:00", "07:32:00", "07:32:00.5", "1979-05-27t07:32:00z",
        # 字符串
        '"v"', "'v'", '"a b"', "'a b'", '"esc\\n"', '"中文😀"', "'中文'", '"\\u0041"',
        '"""line1\nline2"""', "'''line1\nline2'''", '"""a"b"""', '"""unterminated',
        '"unterminated', "'unterminated",
        # 容器
        "[]", "[1]", "[1,2]", "[1,2,]", "[1,[2,3]]", "[\n1,\n2\n]",
        "[{a=1},{b=2}]", "[true,false]",
        "{}", "{a=1}", "{a=1,b=2}", "{ a = 1 }", "{a={b=1}}", "{a=[1,2]}",
        "{a=1,}", "{42=true}",
    ]
    cs += scalars

    # 3) key 形式 × value 形式 × '=' 空白变体（双关 token remap 的核心覆盖）
    keys = ["a", "abc", "A1", "_x", "-y", "x_y", "42", "true", "false", "中文",
            '"quoted key"', "'quoted'", "a.b", 'a."b".c', "42.b", "true.x", "a.b.c", "a..b"]
    vals = ["v", "42", "3.14", "true", "false", "1979-05-27", "1979-05-27T07:32:00Z",
            '"v"', "'v'", '"""a\nb"""', "'''a\nb'''", "[1,2]", "{a=1}", "[]", "{}",
            "中文", "😀"]
    eqs = ["=", " = ", "\t=\t", "=\n", " =\t"]
    for k, v, eq in itertools.product(keys, vals, eqs):
        cs.append(k + eq + v)

    # 4) 表头 × body：TABLE / ARRAY_TABLE 区间与换行归属
    headers = ["[t]", "[[t]]", "[a.b]", "[[a.b]]", "[ a ]", "[a . b]", "[42]",
               "['q']", '["q"]', "[]", "[", "[[a]", "[a]]", "[[[[a]]]]", "[true]", "[a.b.c]"]
    bodies = ["", "\n", "\na=1\n", "\n#c\n", "\na=1\nb=2\n", "\n\na = [1,2]\n",
              " \n # c\n x=1\n"]
    for h, b in itertools.product(headers, bodies):
        cs.append(h + b)

    # 5) 空白/注释位置矩阵
    for pre, post in itertools.product(
        ["", " ", "\n", "\r\n", "\t", "#c\n", " \n "],
        ["", " ", "\n", "#c", "\r\n", "\n\n"],
    ):
        cs.append(pre + "k=1" + post)

    # 6) 错误恢复路径
    cs += ["@", "@#", "中文", "中文字", "k=@", "=1", "[a", "a=", '"unterminated',
           "'unterminated", '"""unclosed', "k = [1,", "k = {a=1", "k..v=1",
           "a.b.c=1\na.b=2", "😀", "@ @ @", "= = =", "[a]\n@\nb=1", "k=1\n@\nk=2"]

    # 7) 多结构混合文件
    cs += [
        "[a]\nx=1\n[b]\ny=2\n",
        "[[p]]\nn=1\n[[p]]\nn=2\n",
        "a.b.c=1\n[a]\nb.c=2\n",
        "# top\na=1 # inline\n[b]\n# in\nc='v' # tail\n",
        "k=[\n  1,\n  2,\n]\n[b]\nx={ a=1, b=2 }\n",
        "a=1\r\n[b]\r\nc=2\r\n",
        "中文键=1\n[表]\n键='值'\n",
    ]

    # 8) 标点 / 结构 token 单独与残片
    cs += ["=", "[", "]", "{", "}", ",", ".", "[[", "]]", "[]", "{}",
           "[.", ".]", "a=", "=a", "[a", "a]", "{a", "a}"]

    return cs


if __name__ == "__main__":
    write("simple-cases.txt", make_simple())
    write("toml-cases.txt", make_toml())
