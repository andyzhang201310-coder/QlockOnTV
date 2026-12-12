# -*- coding: utf-8 -*-
"""筛「小学必备词汇」题库里「不止一个选项说得通」的题。

真机反馈：`【单词词义】「village」的中文意思是？` 选项里 B 乡村 / D 村庄 都算对。
根因是干扰项直接从「同页码（同一课）」的词里抽，同课词往往就是近义词
（village / countryside / town 挤在一页）。

三种筛法：
  --local    纯本地规则，不联网：字面重叠、包含、英文同词根、预置冲突表
  --screen   调 OpenAI 兼容接口按批判「小学老师会不会也认这一个」→ 写 tools/vocab_audit.json
  --report   把两份结果合并成清单（追问/复核用）

用法：
  python tools/audit_vocab_options.py --local
  python tools/audit_vocab_options.py --screen          # 需要 DEEPSEEK_API_KEY 或 build/ai_key.txt
  python tools/audit_vocab_options.py --report --write  # 把确认的冲突对写进 tools/vocab_conflicts.txt

`vocab_conflicts.txt` 每行 `释义A<TAB>释义B`，build_vocab_bank.py 会拒绝让这两条释义
同时出现在一道题里（对称、可累积、幂等）。
"""
import io
import json
import os
import re
import sys
import time
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BANK = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'questions.json')
AUDIT = os.path.join(ROOT, 'tools', 'vocab_audit.json')
CONFLICTS = os.path.join(ROOT, 'tools', 'vocab_conflicts.txt')
KEY_FILE = os.path.join(ROOT, 'build', 'ai_key.txt')
PREFIX = 'vocab-'
SUBJECT = '小学必备词汇'

PAT_WORD = re.compile(r'「([^」]+)」')
# 小学阶段可以忽略的虚词/量词，避免「的」「了」这类字把两条完全不同的释义判成相像
STOP = set('的地得了着和与及或是有在把被让给对从向就都也还很更最个只条件块张片支把台本套双')
EN_COMMON = ('the', 'a', 'an')


def load_json(path):
    with io.open(path, encoding='utf-8') as f:
        return json.load(f)


def questions():
    doc = load_json(BANK)
    out = []
    for q in doc['questions']:
        if str(q.get('id', '')).startswith(PREFIX):
            m = PAT_WORD.search(q.get('q', ''))
            out.append({
                'id': q['id'],
                'word': m.group(1) if m else '',
                'options': q['options'],
                'answer': q['answer'],
            })
    return out


def norm(s):
    s = (s or '').strip()
    s = re.sub(r'[（(][^）)]*[）)]', '', s)      # 去掉括号里的补充
    s = re.sub(r'[\s；;，,。.、·\-—…"“”\'‘’]', '', s)
    s = re.sub(r'^(的|地|得)', '', s)
    return s


def chars(s):
    return set(c for c in norm(s) if c not in STOP)


def local_flags(items):
    """不联网的粗筛：字面像 / 同词根 / 冲突表命中。"""
    conf = set(load_conflicts())
    flags = []
    for it in items:
        bad = []
        right = it['options'][it['answer']]
        for i, opt in enumerate(it['options']):
            if i == it['answer']:
                continue
            reason = ''
            a, b = norm(right), norm(opt)
            if not a or not b:
                continue
            if (a, b) in conf or (b, a) in conf:
                reason = 'conflict-table'
            elif a in b or b in a:
                reason = 'substring'
            else:
                overlap = chars(right) & chars(opt)
                if len(overlap) >= 2 or (len(overlap) == 1 and min(len(chars(right)), len(chars(opt))) <= 2):
                    reason = 'shared-char:' + ''.join(sorted(overlap))
            if reason:
                bad.append({'index': i, 'text': opt, 'why': reason})
        if bad:
            flags.append({'id': it['id'], 'word': it['word'], 'answer': right,
                          'bad': bad, 'src': 'local'})
    return flags


# ------------------------------------------------------------------ AI 批量判

def api_key():
    k = os.environ.get('DEEPSEEK_API_KEY') or os.environ.get('OPENAI_API_KEY') or ''
    if not k and os.path.exists(KEY_FILE):
        with io.open(KEY_FILE, encoding='utf-8') as f:
            k = f.read().strip()
    return k


def api_base():
    return os.environ.get('AI_BASE_URL', 'https://api.deepseek.com/v1').rstrip('/')


def api_model():
    return os.environ.get('AI_MODEL', 'deepseek-chat')


SYS = ('你是小学英语教研员，正在给家长自建的单词词义题做质检。'
       '每题给一个英文单词、四个中文选项、以及题库标注的正确答案。'
       '你的任务：找出**除标注答案之外、小学老师也会判对**的选项 —— '
       '也就是近义、同义、口语里完全可以互换的说法（例：village 的「乡村」与「村庄」；'
       'theatre 的「影院」与「剧院」）。'
       '不算错的情况：只是同一话题、同一类别的近邻词（如「桌子」与「椅子」），'
       '上位词/下位词（「水果」与「苹果」），以及明显不同的词义。'
       '严格：只报真正会造成「两个选项都对」的，不报模糊联想。'
       '只输出 JSON 数组，元素形如 {"id":"vocab-0001","bad":["B"]}；没有问题的题不要输出。'
       '不要任何解释文字、不要 markdown 代码块。')


def make_prompt(batch):
    lines = []
    for it in batch:
        letters = 'ABCD'[:len(it['options'])]
        opts = ' / '.join('%s.%s' % (l, o) for l, o in zip(letters, it['options']))
        lines.append('%s | %s | 答案 %s.%s | %s' % (
            it['id'], it['word'], letters[it['answer']],
            it['options'][it['answer']], opts))
    return '\n'.join(lines)


def call_ai(batch, retry=2):
    key = api_key()
    if not key:
        raise SystemExit('缺少 API Key：设 DEEPSEEK_API_KEY，或把 key 放到 build/ai_key.txt')
    body = json.dumps({
        'model': api_model(),
        'messages': [{'role': 'system', 'content': SYS},
                     {'role': 'user', 'content': make_prompt(batch)}],
        'temperature': 0,
        'max_tokens': 1500,
    }, ensure_ascii=False).encode('utf-8')
    last = None
    for i in range(retry + 1):
        try:
            req = urllib.request.Request(api_base() + '/chat/completions', data=body,
                                         headers={'Content-Type': 'application/json',
                                                  'Authorization': 'Bearer ' + key})
            with urllib.request.urlopen(req, timeout=120) as r:
                out = json.loads(r.read().decode('utf-8'))
            txt = out['choices'][0]['message']['content'].strip()
            txt = re.sub(r'^```(json)?|```$', '', txt, flags=re.M).strip()
            try:
                data = json.loads(txt)
            except Exception:
                m = re.search(r'\[.*\]', txt, re.S)
                data = json.loads(m.group(0)) if m else []
            return data if isinstance(data, list) else []
        except Exception as e:      # 网络/限流：退避重试
            last = e
            time.sleep(3 * (i + 1))
    print('  ! 批次失败：%s' % last)
    return []


PAIR_SYS = ('你是小学英语教研员。给你成对的中文释义，判断在小学英语词义题里它们能不能互换：'
            '如果孩子选另一个也会被判对（同义、近义、口语等价，如「乡村 / 村庄」「影院 / 剧院」），'
            '回答 1；如果是不同词义、上位词/下位词、只是同一类别，回答 0。'
            '只输出 JSON：{"same":[1,4,7]}，数组里放回答 1 的序号；一个都没有就输出 {"same":[]}。'
            '不要解释、不要代码块。')


def pairs_of(items):
    """枚举题库里所有「正确答案 × 干扰项」的释义对（去重，带回溯索引）。"""
    seen = {}
    for it in items:
        right = it['options'][it['answer']]
        for i, opt in enumerate(it['options']):
            if i == it['answer']:
                continue
            key = tuple(sorted((norm(right), norm(opt))))
            if key[0] == key[1]:
                continue
            seen.setdefault(key, {'a': right, 'b': opt, 'ids': []})['ids'].append(it['id'])
    return list(seen.values())


def screen_pairs(items, size=40):
    pairs = pairs_of(items)
    print('共 %d 对释义，逐对判是否可互换' % len(pairs))
    same = []
    for i in range(0, len(pairs), size):
        batch = pairs[i:i + size]
        body = json.dumps({
            'model': api_model(),
            'messages': [{'role': 'system', 'content': PAIR_SYS},
                         {'role': 'user', 'content': '\n'.join(
                             '%d. %s | %s' % (j + 1, p['a'], p['b'])
                             for j, p in enumerate(batch))}],
            'temperature': 0,
            'max_tokens': 400,
        }, ensure_ascii=False).encode('utf-8')
        got = []
        for attempt in range(3):
            try:
                req = urllib.request.Request(api_base() + '/chat/completions', data=body,
                                             headers={'Content-Type': 'application/json',
                                                      'Authorization': 'Bearer ' + api_key()})
                with urllib.request.urlopen(req, timeout=120) as r:
                    txt = json.loads(r.read().decode('utf-8'))['choices'][0]['message']['content']
                txt = re.sub(r'^```(json)?|```$', '', txt.strip(), flags=re.M).strip()
                data = json.loads(txt) if txt.startswith('{') else {'same': json.loads(txt)}
                got = data.get('same') or []
                break
            except Exception:
                time.sleep(2 * (attempt + 1))
        for n in got:
            try:
                p = batch[int(n) - 1]
            except Exception:
                continue
            same.append(p)
        print('  %d/%d' % (min(i + size, len(pairs)), len(pairs)))
    return same


def merge_pairs(same):
    """把逐对结论并入 vocab_audit.json（保留题级结论）。"""
    rows = load_json(AUDIT) if os.path.exists(AUDIT) else []
    by_word = {}
    for r in rows:
        by_word[r['id']] = r
    for p in same:
        for qid in p['ids']:
            r = by_word.get(qid)
            if not r:
                continue
            texts = [b['text'] for b in r['bad']]
            if p['b'] not in texts:
                r['bad'].append({'index': -1, 'text': p['b'], 'why': 'pair'})
    dump_audit({r['id']: r for r in by_word.values()})
    print('并入库内清单：%d 题' % len(by_word))


def screen(items, size=25, start=0, limit=None):
    done = {}
    if os.path.exists(AUDIT):
        try:
            done = {r['id']: r for r in load_json(AUDIT)}
        except Exception:
            done = {}
    todo = [it for it in items if it['id'] not in done]
    if limit:
        todo = todo[:limit]
    print('待判 %d 题，已完成 %d 题' % (len(todo), len(done)))
    for i in range(start * size, len(todo), size):
        batch = todo[i:i + size]
        verdicts = call_ai(batch)
        by_id = {it['id']: it for it in batch}
        letters = 'ABCD'
        for v in verdicts:
            qid = str(v.get('id', ''))
            it = by_id.get(qid)
            if not it:
                continue
            bad = []
            for L in v.get('bad') or []:
                L = str(L).strip().upper()[:1]
                if L in letters and letters.index(L) < len(it['options']):
                    idx = letters.index(L)
                    if idx != it['answer']:
                        bad.append({'index': idx, 'text': it['options'][idx], 'why': 'ai'})
            if bad:
                done[qid] = {'id': qid, 'word': it['word'], 'answer': it['options'][it['answer']],
                             'bad': bad, 'src': 'ai', 'q': it}
        print('  %d/%d 完成，累计问题题 %d' % (min(i + size, len(todo)), len(todo), len(done)))
        dump_audit(done)
        time.sleep(1)
    return done


def dump_audit(done):
    rows = []
    for qid, r in sorted(done.items()):
        rows.append({'id': qid, 'word': r['word'], 'answer': r['answer'],
                     'bad': r['bad'], 'src': r.get('src', 'ai')})


    with io.open(AUDIT, 'w', encoding='utf-8') as f:
        json.dump(rows, f, ensure_ascii=False, indent=1)


def load_conflicts():
    out = []
    if not os.path.exists(CONFLICTS):
        return out
    with io.open(CONFLICTS, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith('#'):
                continue
            parts = [p for p in re.split(r'\t|\s*\|\s*', line) if p]
            if len(parts) >= 2:
                out.append((norm(parts[0]), norm(parts[1])))
    return out


def write_conflicts(rows):
    pairs = set()
    for r in rows:
        a = norm(r['answer'])
        for b in r['bad']:
            pairs.add(tuple(sorted((a, norm(b['text'])))))
    old = load_conflicts()
    merged = sorted(set(old) | pairs)
    with io.open(CONFLICTS, 'w', encoding='utf-8') as f:
        f.write('# 自动生成 + 人工核对：同一道题里不能同时出现的两条释义（对称，幂等）\n')
        f.write('# 格式：释义A<TAB>释义B\n')
        for a, b in merged:
            f.write('%s\t%s\n' % (a, b))
    return len(merged), len(pairs)


def main():
    items = questions()
    args = sys.argv[1:]
    if not args:
        print('用法：--local | --screen | --report [--write]')
        return
    if '--local' in args:
        flags = local_flags(items)
        print('本地粗筛：%d / %d 题命中' % (len(flags), len(items)))
        for r in flags[:40]:
            print('%s %-14s 答案=%s → %s' % (
                r['id'], r['word'], r['answer'],
                ', '.join('%s(%s)' % (b['text'], b['why']) for b in r['bad'])))
        if not os.path.exists(AUDIT):
            dump_audit({r['id']: r for r in flags})
        return
    if '--screen' in args:
        screen(items)
        return
    if '--pairs' in args:
        same = screen_pairs(items)
        merge_pairs(same)
        print('逐对判出「可互换」%d 对' % len(same))
        for p in same[:30]:
            print('  %s | %s  (%d 题)' % (p['a'], p['b'], len(p['ids'])))
        return
    if '--report' in args:
        rows = load_json(AUDIT) if os.path.exists(AUDIT) else []
        print('清单：%d 题' % len(rows))
        for r in rows:
            print('%s %-14s 答案=%s | 也说得通：%s' % (
                r['id'], r['word'], r['answer'], '、'.join(b['text'] for b in r['bad'])))
        if '--write' in args:
            n, add = write_conflicts(rows)
            print('已写 %s：累计 %d 对（本次新增 %d）' % (CONFLICTS, n, add))
        return


if __name__ == '__main__':
    main()
