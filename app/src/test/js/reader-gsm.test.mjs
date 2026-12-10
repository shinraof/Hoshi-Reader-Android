import assert from 'node:assert/strict';
import fs from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const readerGsmUrl = new URL('../../main/assets/hoshi-web/reader/reader-gsm.js', import.meta.url);
const readerGsmSource = fs.readFileSync(readerGsmUrl, 'utf8');

class MockNode {
    constructor(nodeType) {
        this.nodeType = nodeType;
        this.parentNode = null;
        this.isConnected = true;
    }
}

class MockText extends MockNode {
    constructor(text, rectProvider = () => []) {
        super(3);
        this.textContent = text;
        this.rectProvider = rectProvider;
    }
}

class MockElement extends MockNode {
    constructor(tagName, children = [], dataset = {}) {
        super(1);
        this.tagName = tagName.toUpperCase();
        this.childNodes = [];
        this.dataset = dataset;
        this.rectProvider = () => [];
        for (const child of children) {
            child.parentNode = this;
            this.childNodes.push(child);
        }
    }

    appendChild(child) {
        child.parentNode = this;
        this.childNodes.push(child);
        return child;
    }

    getBoundingClientRect() {
        return this.rectProvider();
    }
}

function el(tag, children = [], dataset = {}) {
    return new MockElement(tag, children, dataset);
}

function txt(value, rectProvider) {
    return new MockText(value, rectProvider);
}

function loadGsmHarness({ bodyChildren = [], measurementOnly = false, vertical = false, pageSize = 100 } = {}) {
    const body = el('body', bodyChildren);
    body.scrollTop = 0;
    body.scrollLeft = 0;

    let clockMs = 1000;
    let wallMs = 1700000000000;
    const posted = [];
    let scrollPos = 0;

    const context = {
        performance: { now: () => clockMs },
        Date: { now: () => wallMs },
        hoshiReaderMeasurement: measurementOnly,
        document: {
            body,
            createRange() {
                let targetNode = null;
                let startOff = 0;
                let endOff = 0;
                return {
                    selectNodeContents(node) {
                        targetNode = node;
                        startOff = 0;
                        endOff = (node.textContent || '').length;
                    },
                    setStart(node, offset) {
                        targetNode = node;
                        startOff = offset;
                    },
                    setEnd(node, offset) {
                        targetNode = node;
                        endOff = offset;
                    },
                    getClientRects() {
                        if (!targetNode || !targetNode.rectProvider) return [];
                        return targetNode.rectProvider(startOff, endOff);
                    },
                    getBoundingClientRect() {
                        const rects = this.getClientRects();
                        return rects[0] || { left: 0, right: 0, top: 0, bottom: 0, width: 0, height: 0 };
                    },
                };
            },
        },
        HoshiGsm: {
            postLines(restoreToken, spine, activeDwellSecs, leaveTs, blocksJson) {
                posted.push({
                    restoreToken,
                    spine,
                    activeDwellSecs,
                    leaveTs,
                    blocks: JSON.parse(blocksJson),
                });
            },
        },
    };
    context.window = context;

    // Provide minimal hoshiReader stub; individual tests override or swap methods.
    context.hoshiReader = {
        chapters: [],
        getScrollContext() {
            return { vertical, pageSize };
        },
        isVertical() {
            return vertical;
        },
        contentViewport() {
            return { left: 0, top: 0, right: vertical ? pageSize : 400, bottom: vertical ? 400 : pageSize, width: vertical ? pageSize : 400, height: vertical ? 400 : pageSize };
        },
        get scrollPos() {
            return scrollPos;
        },
    };

    vm.runInNewContext(readerGsmSource, context);

    return {
        window: context,
        body,
        posted,
        advanceClock(ms) {
            clockMs += ms;
            wallMs += ms;
        },
        setScrollPos(pos) {
            scrollPos = pos;
            if (context.hoshiReader.isVertical()) {
                body.scrollLeft = -pos;
            } else {
                body.scrollTop = pos;
            }
        },
    };
}

test('indexRoot extracts p, non-leaf div, br, direct body text, ruby without rt/rp, and surrogate pairs', () => {
    const bodyChildren = [
        txt('Direct intro'),
        el('div', [
            el('span', [txt('Nested ')]),
            el('ruby', [txt('漢'), el('rp', [txt('(')]), el('rt', [txt('かん')]), el('rp', [txt(')')])]),
            el('br'),
            txt('After break'),
        ]),
        el('script', [txt('ignored script')]),
        el('style', [txt('.ignored { color: red; }')]),
        el('noscript', [txt('ignored noscript')]),
        el('p', [txt('𠮟った')]),
    ];
    const h = loadGsmHarness({ bodyChildren });
    const blocks = h.window.hoshiGsm.indexRoot(h.body);

    assert.deepEqual(
        Array.from(blocks, (b) => ({ startChar: b.startChar, endChar: b.endChar, text: b.text })),
        [
            { startChar: 0, endChar: 12, text: 'Direct intro' },
            { startChar: 12, endChar: 20, text: 'Nested 漢' },
            { startChar: 20, endChar: 31, text: 'After break' },
            // "𠮟" is 1 code point (surrogate pair = 2 UTF-16 code units), plus "った" = 3 Unicode chars total
            { startChar: 31, endChar: 34, text: '𠮟った' },
        ],
    );
});

test('paginated vertical-rl uses Y axis, cross-page tail Attribution, forward vs backward turns, and dwell timing', () => {
    let scrollY = 0;
    const p1Node = txt('Page one line', () => [{ left: 10, right: 30, top: 20 - scrollY, bottom: 80 - scrollY, width: 20, height: 60 }]);
    // Cross-page paragraph: first rect on page 0 (top 80..95), tail rect on page 1 (top 110..150)
    const crossNode = txt('Cross page line', () => [
        { left: 10, right: 30, top: 80 - scrollY, bottom: 95 - scrollY, width: 20, height: 15 },
        { left: 10, right: 30, top: 110 - scrollY, bottom: 150 - scrollY, width: 20, height: 40 },
    ]);
    const p2Node = txt('Page two only', () => [{ left: 10, right: 30, top: 160 - scrollY, bottom: 190 - scrollY, width: 20, height: 30 }]);

    const h = loadGsmHarness({
        bodyChildren: [el('p', [p1Node]), el('p', [crossNode]), el('p', [p2Node])],
        vertical: true,
        pageSize: 100,
    });

    h.window.hoshiGsm.configure({
        mode: 'paginated',
        enabled: true,
        restoreToken: 'tok-v',
        spine: 3,
    });

    // Simulate landing at page 0 (restore complete -> resetSnapshot)
    h.window.hoshiGsm.paginated.resetSnapshot();
    assert.equal(h.posted.length, 0);

    // Pause dwell mid-page (modal open/close)
    h.advanceClock(1000);
    h.window.hoshiGsm.setActive(false);
    h.advanceClock(5000); // Should not count while inactive
    h.window.hoshiGsm.setActive(true);
    h.advanceClock(500);

    // Turn forward from page 0 to page 1
    const pending0 = h.window.hoshiGsm.paginated.takePending();
    scrollY = 100;
    h.window.hoshiGsm.paginated.emit(pending0);
    h.window.hoshiGsm.paginated.resetSnapshot();

    assert.equal(h.posted.length, 1);
    assert.equal(h.posted[0].restoreToken, 'tok-v');
    assert.equal(h.posted[0].spine, 3);
    assert.ok(Math.abs(h.posted[0].activeDwellSecs - 1.5) < 0.05);
    assert.deepEqual(h.posted[0].blocks.map((b) => b.text), ['Page one line']);

    // Turn forward from page 1 to page 2 -> emits cross-page block and page two block
    h.advanceClock(2000);
    const pending1 = h.window.hoshiGsm.paginated.takePending();
    scrollY = 200;
    h.window.hoshiGsm.paginated.emit(pending1);
    h.window.hoshiGsm.paginated.resetSnapshot();

    assert.equal(h.posted.length, 2);
    assert.deepEqual(h.posted[1].blocks.map((b) => b.text), ['Cross page line', 'Page two only']);

    // Turn backward to page 1 -> resets snapshot without emitting
    scrollY = 100;
    h.window.hoshiGsm.paginated.resetSnapshot();
    assert.equal(h.posted.length, 2);
});

test('paginated horizontal-tb uses X axis and reindexes when a late node disconnects', () => {
    let scrollX = 0;
    const node1 = txt('First horizontal', () => [{ left: 10 - scrollX, right: 80 - scrollX, top: 10, bottom: 30, width: 70, height: 20 }]);
    const node2Old = txt('Second stale', () => [{ left: 120 - scrollX, right: 190 - scrollX, top: 10, bottom: 30, width: 70, height: 20 }]);
    const p2 = el('p', [node2Old]);

    const h = loadGsmHarness({
        bodyChildren: [el('p', [node1]), p2],
        vertical: false,
        pageSize: 100,
    });

    h.window.hoshiGsm.configure({
        mode: 'paginated',
        enabled: true,
        restoreToken: 'tok-h',
        spine: 1,
    });
    h.window.hoshiGsm.paginated.resetSnapshot();
    h.advanceClock(1000);

    // Mutate only the second paragraph (simulate cue wrapping on node2 while node1 stays connected)
    node2Old.isConnected = false;
    const node2Fresh = txt('Second refreshed', () => [{ left: 110 - scrollX, right: 190 - scrollX, top: 10, bottom: 30, width: 80, height: 20 }]);
    node2Fresh.parentNode = p2;
    p2.childNodes = [node2Fresh];

    const pending0 = h.window.hoshiGsm.paginated.takePending();
    scrollX = 100;
    h.window.hoshiGsm.paginated.emit(pending0);
    h.window.hoshiGsm.paginated.resetSnapshot();
    h.advanceClock(1000);

    const pending1 = h.window.hoshiGsm.paginated.takePending();
    scrollX = 200;
    h.window.hoshiGsm.paginated.emit(pending1);

    assert.equal(h.posted.length, 2);
    assert.deepEqual(h.posted[0].blocks.map((b) => b.text), ['First horizontal']);
    assert.deepEqual(h.posted[1].blocks.map((b) => b.text), ['Second refreshed']);
});

test('measurementOnly suppresses all GSM emission', () => {
    const node1 = txt('Measured line', () => [{ left: 10, right: 90, top: 10, bottom: 30, width: 80, height: 20 }]);
    const h = loadGsmHarness({
        bodyChildren: [el('p', [node1])],
        measurementOnly: true,
        vertical: false,
        pageSize: 100,
    });

    h.window.hoshiGsm.configure({
        mode: 'paginated',
        enabled: true,
        restoreToken: 'tok-m',
        spine: 0,
    });
    h.window.hoshiGsm.paginated.resetSnapshot();
    h.advanceClock(2000);
    const pending = h.window.hoshiGsm.paginated.takePending();
    assert.equal(pending, null);
    h.window.hoshiGsm.paginated.emit(pending);
    assert.equal(h.posted.length, 0);
});

test('continuous horizontal-tb unbroken scroll >2.5 viewports captures all lines and >4.0 jump resets', () => {
    let scrollY = 0;
    // Viewport height = 100. Place 6 blocks across 0..350 (3.5 viewports), spanning 2 chapters.
    const makeBlock = (text, top, bottom) => {
        const node = txt(text, () => [{ left: 0, right: 300, top: top - scrollY, bottom: bottom - scrollY, width: 300, height: bottom - top }]);
        return el('p', [node]);
    };

    const ch0 = el('section', [
        makeBlock('H-Line 1', 10, 40),
        makeBlock('H-Line 2', 60, 90),
        makeBlock('H-Line 3', 110, 140),
        makeBlock('H-Line 4', 160, 190),
    ], { hoshiChapter: '0' });
    ch0.rectProvider = () => ({ top: 0 - scrollY, bottom: 200 - scrollY, left: 0, right: 300 });

    const ch1 = el('section', [
        makeBlock('H-Line 5', 210, 240),
        makeBlock('H-Line 6', 260, 290),
        makeBlock('H-Line 7', 800, 840),
    ], { hoshiChapter: '1' });
    ch1.rectProvider = () => ({ top: 200 - scrollY, bottom: 900 - scrollY, left: 0, right: 300 });

    const h = loadGsmHarness({
        bodyChildren: [ch0, ch1],
        vertical: false,
        pageSize: 100,
    });
    h.window.hoshiReader.chapters = [ch0, ch1];

    h.window.hoshiGsm.configure({
        mode: 'continuous',
        enabled: true,
        restoreToken: 'tok-cont-h',
    });
    h.window.hoshiGsm.continuous.resetSnapshot();

    // Unbroken scroll across 3.0 viewports (300px) in ticks of 80px (without settling between ticks)
    for (const nextY of [80, 160, 240, 300]) {
        h.advanceClock(600);
        scrollY = nextY;
        h.setScrollPos(nextY);
        h.window.hoshiGsm.continuous.onScrollTick();
    }
    h.advanceClock(300);
    h.window.hoshiGsm.continuous.onScrollSettled();

    assert.equal(h.posted.length, 2);
    assert.equal(h.posted[0].spine, 0);
    assert.deepEqual(
        h.posted[0].blocks.map((b) => b.text),
        ['H-Line 1', 'H-Line 2', 'H-Line 3', 'H-Line 4'],
    );
    assert.equal(h.posted[1].spine, 1);
    assert.deepEqual(
        h.posted[1].blocks.map((b) => b.text),
        ['H-Line 5', 'H-Line 6'],
    );

    // Jump > 4.0 viewports (>400px in one tick) must reset cleanly without emitting H-Line 7
    h.advanceClock(1000);
    scrollY = 850;
    h.setScrollPos(850);
    h.window.hoshiGsm.continuous.onScrollSettled();
    assert.equal(h.posted.length, 2);
});

test('continuous vertical-rl unbroken scroll >2.5 viewports captures passed lines right-to-left', () => {
    let scrollX = 0; // positive reading progress; document.body.scrollLeft = -scrollX
    // Viewport width = 100 (right=100, left=0). At scrollX=0, reading pos r has visual right = 100 - pos + scrollX, visual left = 100 - endPos + scrollX.
    // Specifically: viewport.start(r) = 100 - r.right; viewport.end(r) = 100 - r.left.
    const makeVBlock = (text, startX, endX) => {
        const node = txt(text, () => [
            {
                left: 100 - endX + scrollX,
                right: 100 - startX + scrollX,
                top: 0,
                bottom: 400,
                width: endX - startX,
                height: 400,
            },
        ]);
        return el('p', [node]);
    };

    const ch0 = el('section', [
        makeVBlock('V-Line 1', 10, 40),
        makeVBlock('V-Line 2', 110, 140),
        makeVBlock('V-Line 3', 210, 240),
        makeVBlock('V-Line 4', 320, 360),
    ], { hoshiChapter: '0' });
    ch0.rectProvider = () => ({ left: 100 - 400 + scrollX, right: 100 + scrollX, top: 0, bottom: 400 });

    const h = loadGsmHarness({
        bodyChildren: [ch0],
        vertical: true,
        pageSize: 100,
    });
    h.window.hoshiReader.chapters = [ch0];

    h.window.hoshiGsm.configure({
        mode: 'continuous',
        enabled: true,
        restoreToken: 'tok-cont-v',
    });
    h.window.hoshiGsm.continuous.resetSnapshot();

    for (const nextX of [90, 180, 270]) {
        h.advanceClock(700);
        scrollX = nextX;
        h.setScrollPos(nextX);
        h.window.hoshiGsm.continuous.onScrollTick();
    }
    h.advanceClock(200);
    h.window.hoshiGsm.continuous.onScrollSettled();

    assert.equal(h.posted.length, 1);
    assert.equal(h.posted[0].spine, 0);
    assert.deepEqual(
        h.posted[0].blocks.map((b) => b.text),
        ['V-Line 1', 'V-Line 2', 'V-Line 3'],
    );
});
