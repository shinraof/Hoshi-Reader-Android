(function(global) {
  'use strict';

  var SKIP_SUBTREE_TAGS = new Set(['rt', 'rp', 'script', 'style', 'noscript']);
  var BLOCK_TAGS = new Set([
    'address', 'article', 'aside', 'blockquote', 'dd', 'div', 'dl', 'dt',
    'fieldset', 'figcaption', 'footer', 'form', 'h1', 'h2', 'h3', 'h4',
    'h5', 'h6', 'header', 'hr', 'li', 'main', 'nav', 'ol', 'p', 'pre',
    'section', 'table', 'td', 'th', 'tr', 'ul'
  ]);

  function cleanText(text) {
    return String(text || '')
      .replace(/[\r\n]+/g, ' ')
      .replace(/[ \t]+/g, ' ')
      .trim();
  }

  function trimStartLength(text) {
    return text.length - text.trimStart().length;
  }

  function trimEndLength(text) {
    return text.length - text.trimEnd().length;
  }

  function charCount(text) {
    return Array.from(text).length;
  }

  function collectRectsForEntry(range, entry) {
    if (entry.startOffset === 0 && entry.endOffset === (entry.node.textContent || '').length) {
      range.selectNodeContents(entry.node);
    } else {
      range.setStart(entry.node, entry.startOffset);
      range.setEnd(entry.node, entry.endOffset);
    }
    var rects = range.getClientRects ? range.getClientRects() : null;
    if (rects && rects.length) return rects;
    var box = range.getBoundingClientRect ? range.getBoundingClientRect() : null;
    return box ? [box] : [];
  }

  function firstNonZeroRect(block, reusableRange) {
    var range = reusableRange || document.createRange();
    for (var i = 0; i < block.nodes.length; i++) {
      var rects = collectRectsForEntry(range, block.nodes[i]);
      for (var j = 0; j < rects.length; j++) {
        var r = rects[j];
        if (r && r.width > 0 && r.height > 0) return r;
      }
    }
    return null;
  }

  function lastNonZeroRect(block, reusableRange) {
    var range = reusableRange || document.createRange();
    for (var i = block.nodes.length - 1; i >= 0; i--) {
      var rects = collectRectsForEntry(range, block.nodes[i]);
      for (var j = rects.length - 1; j >= 0; j--) {
        var r = rects[j];
        if (r && r.width > 0 && r.height > 0) return r;
      }
    }
    return null;
  }

  function blockNeedsReindex(block) {
    for (var i = 0; i < block.nodes.length; i++) {
      if (block.nodes[i].node.isConnected === false) return true;
    }
    return false;
  }

  function listNeedsReindex(list) {
    for (var i = 0; i < list.length; i++) {
      if (blockNeedsReindex(list[i])) return true;
    }
    return false;
  }

  function indexRoot(rootEl) {
    if (!rootEl) return [];
    var epoch = 0;
    var currentAcc = null;
    var entries = [];
    var cursor = 0;

    function bumpEpoch() {
      epoch += 1;
      currentAcc = null;
    }

    function visit(node) {
      if (!node) return;
      if (node.nodeType === 3) {
        var raw = node.textContent || '';
        if (!raw.length) return;
        var rawLen = charCount(raw);
        var nodeStart = cursor;
        cursor += rawLen;

        if (!currentAcc || currentAcc.epoch !== epoch) {
          currentAcc = {
            epoch: epoch,
            parts: [],
            nodeEntries: [],
            startChar: nodeStart,
            endChar: cursor
          };
          entries.push(currentAcc);
        } else {
          currentAcc.endChar = cursor;
        }
        currentAcc.parts.push(raw);
        currentAcc.nodeEntries.push({
          node: node,
          startChar: nodeStart,
          endChar: cursor,
          utf16Len: raw.length
        });
        return;
      }

      if (node.nodeType !== 1) return;
      var tag = String(node.tagName || '').toLowerCase();
      if (SKIP_SUBTREE_TAGS.has(tag)) return;
      if (tag === 'br') {
        bumpEpoch();
        return;
      }
      var isBlock = node !== rootEl && BLOCK_TAGS.has(tag);
      if (isBlock) bumpEpoch();
      var children = node.childNodes || [];
      for (var i = 0; i < children.length; i++) {
        visit(children[i]);
      }
      if (isBlock) bumpEpoch();
    }

    visit(rootEl);

    var blocks = [];
    for (var i = 0; i < entries.length; i++) {
      var acc = entries[i];
      if (!acc.parts.length) continue;
      var joined = acc.parts.join('');
      var text = cleanText(joined);
      if (!text) continue;

      var lead = trimStartLength(joined);
      var trail = trimEndLength(joined);
      var leadChars = lead > 0 ? charCount(joined.slice(0, lead)) : 0;
      var trailChars = trail > 0 ? charCount(joined.slice(joined.length - trail)) : 0;
      var startChar = acc.startChar + leadChars;
      var endChar = Math.max(startChar + 1, acc.endChar - trailChars);

      var trimmedNodes = [];
      for (var j = 0; j < acc.nodeEntries.length; j++) {
        var ne = acc.nodeEntries[j];
        if (ne.endChar <= startChar || ne.startChar >= endChar) continue;
        var rawText = ne.node.textContent || '';
        var sliceStart = 0;
        var sliceEnd = rawText.length;
        if (ne.startChar < startChar) {
          var skipStart = trimStartLength(rawText);
          sliceStart = Math.min(sliceEnd, skipStart);
        }
        if (ne.endChar > endChar) {
          var skipEnd = trimEndLength(rawText);
          sliceEnd = Math.max(sliceStart, sliceEnd - skipEnd);
        }
        if (sliceEnd > sliceStart) {
          trimmedNodes.push({
            node: ne.node,
            startOffset: sliceStart,
            endOffset: sliceEnd
          });
        }
      }
      if (!trimmedNodes.length) continue;

      blocks.push({
        startChar: startChar,
        endChar: endChar,
        text: text,
        nodes: trimmedNodes
      });
    }

    return blocks;
  }

  var state = {
    mode: 'paginated',
    restoreToken: '',
    spine: 0
  };

  var paginated = (function() {
    var enabled = false;
    var active = true;
    var indexed = null;
    var currentBlocks = [];
    var dwellMs = 0;
    var activeSince = null;

    function resetTimer() {
      dwellMs = 0;
      activeSince = active ? performance.now() : null;
    }

    function currentElapsedSecs() {
      var now = performance.now();
      var running = active && activeSince !== null ? Math.max(0, now - activeSince) : 0;
      return (dwellMs + running) / 1000;
    }

    function ensureIndexed() {
      if (indexed && indexed.length && listNeedsReindex(indexed)) {
        indexed = null;
      }
      if (!indexed) indexed = indexRoot(document.body);
      return indexed;
    }

    function visibleBlocks() {
      if (!enabled || global.hoshiReaderMeasurement) return [];
      var reader = global.hoshiReader;
      if (!reader || typeof reader.getScrollContext !== 'function') return [];
      var context = reader.getScrollContext();
      var pageSize = context.pageSize;
      if (!pageSize || pageSize <= 0) return [];
      var vertical = !!context.vertical;
      var blocks = ensureIndexed();
      var range = document.createRange();
      var out = [];

      for (var i = 0; i < blocks.length; i++) {
        var block = blocks[i];
        var rect = lastNonZeroRect(block, range);
        if (!rect) continue;
        var tailStart = vertical ? rect.top : rect.left;
        var tailEnd = vertical ? rect.bottom : rect.right;
        if (tailEnd > 1 && tailStart < pageSize - 1) {
          out.push({
            startChar: block.startChar,
            endChar: block.endChar,
            text: block.text
          });
        }
      }
      return out;
    }

    return {
      setEnabled: function(next) {
        var flag = !!next && !global.hoshiReaderMeasurement;
        if (flag === enabled) return;
        enabled = flag;
        if (!enabled) {
          currentBlocks = [];
          dwellMs = 0;
          activeSince = null;
        } else {
          this.resetSnapshot();
        }
      },
      setActive: function(next) {
        var flag = !!next;
        if (flag === active) return;
        var now = performance.now();
        if (!flag && activeSince !== null) {
          dwellMs += Math.max(0, now - activeSince);
          activeSince = null;
        } else if (flag) {
          activeSince = now;
        }
        active = flag;
      },
      invalidateIndex: function() {
        indexed = null;
      },
      resetSnapshot: function() {
        if (!enabled || global.hoshiReaderMeasurement) return;
        currentBlocks = visibleBlocks();
        resetTimer();
      },
      peekPending: function() {
        if (!enabled || global.hoshiReaderMeasurement || !currentBlocks.length) return null;
        return {
          blocks: currentBlocks,
          activeDwellSecs: currentElapsedSecs(),
          leaveTs: Date.now() / 1000
        };
      },
      takePending: function() {
        var pending = this.peekPending();
        currentBlocks = [];
        resetTimer();
        return pending;
      },
      emit: function(pending) {
        if (!enabled || global.hoshiReaderMeasurement || !pending || !pending.blocks.length) return;
        global.HoshiGsm?.postLines?.(
          state.restoreToken,
          state.spine,
          pending.activeDwellSecs,
          pending.leaveTs,
          JSON.stringify(pending.blocks)
        );
      }
    };
  })();

  var continuous = (function() {
    var enabled = false;
    var active = true;
    var lastScrollPos = null;
    var cache = new WeakMap();
    var visible = new Map();
    var pendingExit = [];

    function readingScrollPos() {
      var reader = global.hoshiReader;
      return reader.isVertical() ? -document.body.scrollLeft : document.body.scrollTop;
    }

    function sectionViewport(reader) {
      var viewport = reader.contentViewport();
      var vertical = reader.isVertical();
      if (vertical) {
        return {
          size: viewport.width,
          start: function(r) { return viewport.right - r.right; },
          end: function(r) { return viewport.right - r.left; }
        };
      }
      return {
        size: viewport.height,
        start: function(r) { return r.top - viewport.top; },
        end: function(r) { return r.bottom - viewport.top; }
      };
    }

    function chapterSpineIndex(sectionEl, fallbackIndex) {
      var attr = sectionEl.dataset ? sectionEl.dataset.hoshiChapter : null;
      var parsed = attr != null ? Number(attr) : NaN;
      return Number.isFinite(parsed) ? parsed : fallbackIndex;
    }

    function blocksForSection(sectionEl) {
      var list = cache.get(sectionEl);
      if (list && list.length && listNeedsReindex(list)) {
        list = null;
      }
      if (!list) {
        list = indexRoot(sectionEl);
        cache.set(sectionEl, list);
      }
      return list;
    }

    function scanVisible(now) {
      var reader = global.hoshiReader;
      var chapters = reader?.chapters;
      if (!chapters || !chapters.length) return;
      var viewport = sectionViewport(reader);
      if (!viewport.size || viewport.size <= 0) return;
      var range = document.createRange();

      for (var i = 0; i < chapters.length; i++) {
        var sectionEl = chapters[i];
        var sRect = sectionEl.getBoundingClientRect();
        if (viewport.start(sRect) >= viewport.size || viewport.end(sRect) < 0) continue;

        var spine = chapterSpineIndex(sectionEl, i);
        var blocks = blocksForSection(sectionEl);
        for (var j = 0; j < blocks.length; j++) {
          var block = blocks[j];
          var firstRect = firstNonZeroRect(block, range);
          var tailRect = lastNonZeroRect(block, range);
          if (!firstRect || !tailRect) continue;

          if (viewport.start(firstRect) < viewport.size && viewport.end(tailRect) >= 0) {
            var key = spine + ':' + block.startChar + '-' + block.endChar;
            if (!visible.has(key)) {
              visible.set(key, {
                key: key,
                block: block,
                sectionEl: sectionEl,
                spine: spine,
                startChar: block.startChar,
                endChar: block.endChar,
                text: block.text,
                dwellMs: 0,
                activeSince: active ? now : null
              });
            }
          }
        }
      }
    }

    function captureTransitions(now, leaveTs) {
      var reader = global.hoshiReader;
      if (!reader?.chapters?.length) return;
      var viewport = sectionViewport(reader);
      var cur = readingScrollPos();
      if (lastScrollPos === null || !viewport.size || viewport.size <= 0) {
        lastScrollPos = cur;
        visible.clear();
        pendingExit = [];
        scanVisible(now);
        return;
      }
      var delta = cur - lastScrollPos;
      lastScrollPos = cur;
      if (delta < -5 || delta > viewport.size * 4.0) {
        visible.clear();
        pendingExit = [];
        scanVisible(now);
        return;
      }

      var range = document.createRange();
      visible.forEach(function(entry, key) {
        if (entry.block.nodes.length && blockNeedsReindex(entry.block)) {
          visible.delete(key);
          return;
        }
        var tailRect = lastNonZeroRect(entry.block, range);
        if (!tailRect) return;
        if (viewport.end(tailRect) < 0) {
          var entryDwellMs = entry.dwellMs +
            (active && entry.activeSince !== null ? Math.max(0, now - entry.activeSince) : 0);
          pendingExit.push({
            spine: entry.spine,
            startChar: entry.startChar,
            endChar: entry.endChar,
            text: entry.text,
            dwellMs: entryDwellMs,
            leaveTs: leaveTs
          });
          visible.delete(key);
        }
      });

      scanVisible(now);
    }

    return {
      setEnabled: function(next) {
        var flag = !!next && !global.hoshiReaderMeasurement;
        if (flag === enabled) return;
        enabled = flag;
        if (!enabled) {
          visible.clear();
          pendingExit = [];
          lastScrollPos = null;
        } else {
          this.resetSnapshot();
        }
      },
      setActive: function(next) {
        var flag = !!next;
        if (flag === active) return;
        var now = performance.now();
        visible.forEach(function(entry) {
          if (!flag && entry.activeSince !== null) {
            entry.dwellMs += Math.max(0, now - entry.activeSince);
            entry.activeSince = null;
          } else if (flag) {
            entry.activeSince = now;
          }
        });
        active = flag;
      },
      invalidateChapter: function(root) {
        if (root) cache.delete(root);
      },
      resetSnapshot: function() {
        visible.clear();
        pendingExit = [];
        if (!enabled || global.hoshiReaderMeasurement) {
          lastScrollPos = null;
          return;
        }
        if (!global.hoshiReader?.chapters?.length) return;
        lastScrollPos = readingScrollPos();
        scanVisible(performance.now());
      },
      onScrollTick: function() {
        if (!enabled || global.hoshiReaderMeasurement) return;
        captureTransitions(performance.now(), Date.now() / 1000);
      },
      onScrollSettled: function() {
        if (!enabled || global.hoshiReaderMeasurement) return;
        captureTransitions(performance.now(), Date.now() / 1000);
        if (!pendingExit.length) return;

        var bySpine = new Map();
        for (var i = 0; i < pendingExit.length; i++) {
          var item = pendingExit[i];
          var bucket = bySpine.get(item.spine);
          if (!bucket) {
            bucket = { maxDwellMs: 0, maxLeaveTs: item.leaveTs, blocks: [] };
            bySpine.set(item.spine, bucket);
          }
          if (item.dwellMs > bucket.maxDwellMs) bucket.maxDwellMs = item.dwellMs;
          if (item.leaveTs > bucket.maxLeaveTs) bucket.maxLeaveTs = item.leaveTs;
          bucket.blocks.push({
            startChar: item.startChar,
            endChar: item.endChar,
            text: item.text
          });
        }
        pendingExit = [];

        var spines = Array.from(bySpine.keys()).sort(function(a, b) { return a - b; });
        for (var j = 0; j < spines.length; j++) {
          var spine = spines[j];
          var group = bySpine.get(spine);
          group.blocks.sort(function(a, b) { return a.startChar - b.startChar; });
          global.HoshiGsm?.postLines?.(
            state.restoreToken,
            spine,
            group.maxDwellMs / 1000,
            group.maxLeaveTs,
            JSON.stringify(group.blocks)
          );
        }
      }
    };
  })();

  global.hoshiGsm = {
    indexRoot: indexRoot,
    paginated: paginated,
    continuous: continuous,
    configure: function(opts) {
      if (!opts) return;
      state.mode = opts.mode === 'continuous' ? 'continuous' : 'paginated';
      if (typeof opts.restoreToken === 'string') state.restoreToken = opts.restoreToken;
      if (typeof opts.spine === 'number') state.spine = opts.spine;
      this.setEnabled(!!opts.enabled);
    },
    setRestoreToken: function(token) {
      if (typeof token === 'string') state.restoreToken = token;
    },
    setEnabled: function(enabled) {
      if (state.mode === 'continuous') continuous.setEnabled(enabled);
      else paginated.setEnabled(enabled);
    },
    setActive: function(active) {
      if (state.mode === 'continuous') continuous.setActive(active);
      else paginated.setActive(active);
    }
  };
})(window);
