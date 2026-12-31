// Finds console.log/info/warn/error/debug( calls in JS/TS/JSX source and adds the call's location right
// after the opening paren, e.g. console.log(x) -> console.log(<location(line)>,x). Lines are 1-based.
// When the arguments await, it goes after them instead: console.log(await x,<location(line)>). Other
// console calls can run during the await, and would otherwise take each other's location.
// ponytail: a small lexer, not a parser. Strings/comments/templates/regexes are skipped; quoted
// strings never run past a newline, so odd quoting (JSX text like Don't) only costs that line.
const vm = require('vm');

const KINDS = /^console\.(log|info|warn|error|debug)\s*\(/;
const REGEX_AFTER = new Set([...'(,=:[!&|?{};+-*%<>~^']);
const REGEX_KEYWORD = /(?:^|[^\w$])(?:return|typeof|case|do|else|in|of|new|delete|void|throw|yield|await)$/;
const isId = (ch) => ch !== undefined && /[\w$]/.test(ch);

// Is this text exactly a call's arguments? Node's own parser decides, so a closing paren the lexer got
// wrong is never used. TypeScript-only syntax and JSX don't pass; those calls keep the location first.
function isArguments(text) {
  try {
    new vm.Script(`async function* f() { g(${text}\n); [${text}\n]; }`); // parsed, never run
    return true;
  } catch {
    return false;
  }
}

function rewriteConsoleCalls(code, locationFor) {
  const calls = []; // { start, pos, line, last }: pos is where the location goes, last: after the arguments
  const open = []; // brackets not closed yet: '(' '[' '{', or the entry of a console call
  let i = 0, line = 1, prev = '';
  const n = code.length;

  // closes the nearest matching bracket, dropping unclosed ones above it
  function close(bracket) {
    let k = open.length - 1;
    while (k >= 0 && (open[k].line ? '(' : open[k]) !== bracket) k--;
    if (k < 0) return;
    const call = open[k];
    open.length = k;
    if (!call.line) return;
    const args = code.slice(call.start, i);
    if (/\b(?:await|yield)\b/.test(args) && isArguments(args)) {
      call.pos = i;
      call.last = prev === ',' ? 'after comma' : 'after value';
    }
  }

  function skipQuoted(q) {
    for (i++; i < n; i++) {
      const ch = code[i];
      if (ch === '\\') { if (code[i + 1] === '\n') line++; i++; continue; }
      if (ch === q) { i++; return; }
      if (ch === '\n') return;
    }
  }

  function skipTemplate() {
    for (i++; i < n; i++) {
      const ch = code[i];
      if (ch === '\\') { if (code[i + 1] === '\n') line++; i++; continue; }
      if (ch === '`') { i++; return; }
      if (ch === '\n') line++;
      if (ch === '$' && code[i + 1] === '{') {
        const outer = open.length;
        i += 2; scan(true); i--;
        open.length = Math.min(open.length, outer);
      }
    }
  }

  function skipRegex() {
    let inClass = false;
    for (i++; i < n; i++) {
      const ch = code[i];
      if (ch === '\\') { i++; continue; }
      if (ch === '\n') return;
      if (inClass) { if (ch === ']') inClass = false; }
      else if (ch === '[') inClass = true;
      else if (ch === '/') { i++; while (isId(code[i])) i++; return; }
    }
  }

  function scan(untilBrace) {
    let depth = 0;
    while (i < n) {
      const c = code[i];
      if (c === '\n') { line++; i++; continue; }
      if (c === ' ' || c === '\t' || c === '\r') { i++; continue; }
      if (c === '/' && code[i + 1] === '/') { while (i < n && code[i] !== '\n') i++; continue; }
      if (c === '/' && code[i + 1] === '*') {
        const end = code.indexOf('*/', i + 2) < 0 ? n : code.indexOf('*/', i + 2) + 2;
        for (; i < end; i++) if (code[i] === '\n') line++;
        continue;
      }
      if (c === '"' || c === "'") { skipQuoted(c); prev = '"'; continue; }
      if (c === '`') { skipTemplate(); prev = '"'; continue; }
      if (c === '/' && (prev === '' || REGEX_AFTER.has(prev) || REGEX_KEYWORD.test(code.slice(Math.max(0, i - 12), i).trimEnd()))) {
        skipRegex(); prev = '"'; continue;
      }
      if (c === '{') depth++;
      if (c === '}') { if (untilBrace && depth === 0) { i++; return; } depth--; }
      if (c === '(' || c === '[' || c === '{') open.push(c);
      if (c === ')') close('(');
      if (c === ']') close('[');
      if (c === '}') close('{');
      if (c === 'c' && !isId(code[i - 1]) && code[i - 1] !== '.') {
        const m = KINDS.exec(code.slice(i, i + 32));
        if (m) {
          i += m[0].length;
          const call = { start: i, pos: i, line, last: '' };
          calls.push(call);
          open.push(call);
          prev = '(';
          continue;
        }
      }
      prev = c; i++;
    }
  }

  scan(false);
  if (!calls.length) return null;
  let out = '', done = 0;
  for (const { pos, line: at, last } of calls.sort((a, b) => a.pos - b.pos)) {
    out += code.slice(done, pos) + (last === 'after value' ? ',' : '') + locationFor(at) + (last ? '' : ',');
    done = pos;
  }
  return out + code.slice(done);
}

const parseError = (parse, code) => {
  try {
    parse(code);
    return null;
  } catch (e) {
    return (e && e.message) || String(e);
  }
};

// Like rewriteConsoleCalls, but never hands back code that could crash the app's build:
// { code } is the rewritten source (or null: leave the file untouched), { problem } says why not.
// With a parser, a result that no longer parses is dropped. If the original doesn't parse
// either, that parser can't read this language (TS with a JS parser), so the lexer is trusted.
function safeRewrite(code, locationFor, parse) {
  let out;
  try {
    out = rewriteConsoleCalls(code, locationFor);
  } catch (e) {
    return { code: null, problem: `couldn't scan the file (${e && e.message})` };
  }
  if (!out || !parse) return { code: out };
  const error = parseError(parse, out);
  if (!error || parseError(parse, code)) return { code: out };
  return { code: null, problem: `the rewrite would break this file's syntax (${error.split('\n')[0]})` };
}

module.exports = { rewriteConsoleCalls, safeRewrite };
