# -*- coding: utf-8 -*-
"""把《一本·小学英语必备词汇》索引词表生成「小学必备词汇」分类选择题，合并进内置题库。

数据源：
  tools/vocab_index.json  从 PDF 扫描索引 OCR 出的 874 个词条（w=单词，p=原书页码）
  tools/vocab_mean.txt    人工校订的中文释义（题库里没有的词）
  questions.json          现有英语题里已有的「单词 → 中文释义」映射

用法：
  python tools/build_vocab_bank.py            # 只统计，不写文件
  python tools/build_vocab_bank.py --apply   # 生成并合并进 assets/questions.json

题目格式与现有题库一致；subject 用新分类名，后台「答题范围」会据此自动生成
一个可单独勾选的科目 chip（见 admin.html renderScope / Rules.quizSubjects）。
"""
import io
import json
import os
import random
import re
import sys
import collections

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BANK = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'questions.json')
INDEX = os.path.join(ROOT, 'tools', 'vocab_index.json')
MEAN = os.path.join(ROOT, 'tools', 'vocab_mean.txt')
# 近义冲突对（「乡村 / 村庄」这类同时出现就有两个答案的释义）
CONFLICTS = os.path.join(ROOT, 'tools', 'vocab_conflicts.txt')
SUBJECT = '小学必备词汇'
PREFIX = 'vocab-'

PAT_EN = re.compile(r'「([A-Za-z][A-Za-z\s\.\'\-]{0,28})」(?:这个单词)?(?:的中文意思|是什么意思|的意思是|中文是)')
PAT_REV = re.compile(r'(?:哪个英文单词|英语单词|英文).{0,12}意思是?「([^」]+)」')


def load_json(path):
    with io.open(path, encoding='utf-8') as f:
        return json.load(f)


def bank_meanings(questions):
    """从现有英语题里反查 单词 → 中文释义。"""
    m = collections.defaultdict(collections.Counter)
    for q in questions:
        if q.get('subject') != '英语':
            continue
        t, opts, a = q.get('q', ''), q.get('options') or [], q.get('answer', 0)
        if not (0 <= a < len(opts)):
            continue
        hit = PAT_EN.search(t)
        if hit:
            ans = opts[a]
            if re.search(r'[\u4e00-\u9fa5]', ans):
                m[hit.group(1).strip().lower()][ans] += 1
            continue
        rev = PAT_REV.search(t)
        if rev and re.fullmatch(r'[A-Za-z\.\'\-\s]{1,30}', opts[a] or ''):
            m[opts[a].strip().lower()][rev.group(1)] += 1
    return {w: c.most_common(1)[0][0] for w, c in m.items()}


def extra_meanings():
    out = {}
    with io.open(MEAN, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith('#') or '=' not in line:
                continue
            w, m = line.split('=', 1)
            out[w.strip()] = m.strip()
    return out


def bad(m):
    return (not m or len(m) > 16 or '说法' in m or '判断' in m
            or any(c in m for c in '。？！,'))


def norm_gloss(s):
    """与 tools/audit_vocab_options.py 的 norm() 保持一致：冲突表就是按这个口径写的。"""
    s = (s or '').strip()
    s = re.sub(r'[（(][^）)]*[）)]', '', s)
    s = re.sub(r'[\s；;，,。.、·\-—…"“”\'‘’]', '', s)
    return re.sub(r'^(的|地|得)', '', s)


def build(questions):
    words = load_json(INDEX)
    extra = extra_meanings()
    from_bank = bank_meanings(questions)
    unused_extra = set(extra) - {r['w'] for r in words}

    meanings, source = {}, collections.Counter()
    for r in words:
        w = r['w']
        m = extra.get(w)
        if m:
            source['人工校订'] += 1
        else:
            m = from_bank.get(w)
            if m:
                source['现有题库'] += 1
        if bad(m):
            m = from_bank.get(w) or extra.get(w)
        if bad(m):
            raise SystemExit('词条缺少可用释义: %r' % w)
        meanings[w] = m

    # 同页码 = 原书同一课 / 同一话题，优先拿同课词做干扰项
    by_page = collections.defaultdict(list)
    for r in words:
        if r.get('p'):
            by_page[r['p']].append(r['w'])
    pool = sorted(set(meanings.values()))
    # 释义 → 页码（冲突对换掉同课候选后，靠它找「最近一课」的词当替补）
    page_of_gloss = {}
    for r in words:
        page_of_gloss.setdefault(meanings[r['w']], r.get('p', ''))

    def page_no(p):
        try:
            return int(str(p).strip())
        except Exception:
            return 0
    rng = random.Random(20261115)
    # v1.10.12：同课词往往就是近义词（village / countryside / town 挤在一页），
    # 直接拿来当干扰项会出「两个都对」的题（village 的选项里 乡村 与 村庄 并存）。
    # 冲突对由 tools/audit_vocab_options.py --screen 批量判出来，存在 vocab_conflicts.txt。
    conf = set()
    if os.path.exists(CONFLICTS):
        with io.open(CONFLICTS, encoding='utf-8') as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith('#'):
                    continue
                parts = [p for p in re.split(r'\t|\s*\|\s*', line) if p]
                if len(parts) >= 2:
                    a, b = norm_gloss(parts[0]), norm_gloss(parts[1])
                    conf.add((a, b))
                    conf.add((b, a))

    def is_adj(m):
        """中文释义里的形容词最容易认出来：带「的」。词义题的干扰项要和答案同一「牌面」，
        不然 delicious 配「小刀 / 年糕」这种名词，一眼就不像译文。"""
        return 1 if norm_gloss(m).endswith('的') else 0

    def distractors(w, page):
        right = meanings[w]
        # 同课词的释义排前面，后面才是全库释义兜底
        cand = [meanings[x] for x in by_page.get(page, []) if x != w]
        rng.shuffle(cand)
        tail = rng.sample(pool, len(pool))
        cand += tail
        n_right = len(norm_gloss(right))
        here = page_no(page)
        # 排序偏好：① 词性同形（有无「的」）② 离这一课最近 ③ 字数接近
        cand.sort(key=lambda m: (is_adj(m) != is_adj(right),
                                 abs(page_no(page_of_gloss.get(m, '')) - here)
                                 if here and page_of_gloss.get(m) else 999,
                                 abs(len(norm_gloss(m)) - n_right)))
        out = []
        for m in cand:
            if not m or m == right or m in out:
                continue
            # 「肉 / 牛肉」这类互相包含的词不放在同一题里，免得靠字面猜
            if m in right or right in m:
                continue
            # 近义/同义：「乡村 / 村庄」，选哪个都算对，必须换掉
            if (norm_gloss(right), norm_gloss(m)) in conf:
                continue
            out.append(m)
            if len(out) == 3:
                break
        if len(out) < 3:
            raise SystemExit('%s 的干扰项不足' % w)
        return out

    items = []
    for i, r in enumerate(words, 1):
        w, page = r['w'], r.get('p', '')
        opts = [meanings[w]] + distractors(w, page)
        ans = opts[0]
        rng.shuffle(opts)
        # 短语 / 长词更难一点；该分类不分年级，grade=0 表示全年级通用
        star = 1 if len(w) <= 5 and ' ' not in w else (2 if len(w) <= 9 else 3)
        if ' ' in w and len(w) > 12:
            star = 3
        items.append({
            'id': '%s%04d' % (PREFIX, i),
            'subject': SUBJECT,
            'grade': 0,
            'q': '【单词词义】「%s」的中文意思是？' % w,
            'options': opts,
            'answer': opts.index(ans),
            'difficulty': star,
        })

    kept = [q for q in questions if not str(q.get('id', '')).startswith(PREFIX)]
    return kept + items, items, source, unused_extra


def main():
    doc = load_json(BANK)
    merged, items, source, unused = build(doc['questions'])
    print('词条 %d → 生成 %d 题；释义来源 %s' % (len(items), len(items), dict(source)))
    print('原有 %d 题，合并后 %d 题；未用上的补义 %d 条' %
          (len(doc['questions']), len(merged), len(unused)))
    print('答案位置分布:', dict(collections.Counter(q['answer'] for q in items)))
    print('难度分布:', dict(collections.Counter(q['difficulty'] for q in items)))
    print('--- 抽样 6 题 ---')
    for q in (items[0], items[1], items[100], items[300], items[600], items[-1]):
        print(json.dumps(q, ensure_ascii=False))
    if '--apply' not in sys.argv:
        print('\n(dry-run，未写文件；加 --apply 写入)')
        return
    doc['questions'] = merged
    doc['count'] = len(merged)
    # v1.10.12 起干扰项换过（近义冲突表），题库版本必须往上带，设备端才会迁移
    doc['version'] = max(12, int(doc.get('version', 9)))
    doc['note'] = doc.get('note', '') + (
        ' v12 换掉「小学必备词汇」里近义干扰项（village 的 乡村/村庄 这类两个都对）：'
        '冲突对见 tools/vocab_conflicts.txt，由 tools/audit_vocab_options.py 批量判定。')
    with io.open(BANK, 'w', encoding='utf-8') as f:
        json.dump(doc, f, ensure_ascii=False, separators=(',', ':'))
    print('\n已写入 %s (version=%d, count=%d)' % (BANK, doc['version'], len(merged)))


if __name__ == '__main__':
    main()
