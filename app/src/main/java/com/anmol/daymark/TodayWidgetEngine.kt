package com.anmol.daymark

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

/** Whether a Today AI widget is display-only or supports conversational follow-ups. */
internal enum class WidgetInteraction(val label: String) {
    STATIC("Static"),
    TALKABLE("Talkable")
}

/** When a Today AI widget should automatically refresh its data from its configured sources. */
internal enum class WidgetRefresh(val label: String) {
    MANUAL("On tap"),
    DAILY("Daily"),
    ON_OPEN("On open")
}

/** Persistent specification and status of one built-in AI widget on Today. */
internal data class TodayWidgetSpec(
    val id: String = UUID.randomUUID().toString(),
    val templateId: String = "",
    val title: String,
    val prompt: String = "",
    val interaction: WidgetInteraction = WidgetInteraction.TALKABLE,
    val refresh: WidgetRefresh = WidgetRefresh.DAILY,
    val includeDaymark: Boolean = false,
    val includeNotifications: Boolean = false,
    val notificationFilter: String = "mail",
    val includeGmail: Boolean = false,
    val gmailQuery: String = "newer_than:1d",
    val mcpServerIds: List<String> = emptyList(),
    val mcpRefreshCalls: List<McpRefreshCall> = emptyList(),
    val feeds: List<WidgetFeedSource> = emptyList(),
    val manualContext: String = "",
    val dataSchema: String = "",
    val lastUpdatedAt: Long = 0L,
    val lastUpdatedDay: Long = -1L,
    val lastError: String? = null,
    val pinnedHeightDp: Int = 180,
    val order: Int = 0,
    val onToday: Boolean = true
)

/** One turn in a talkable widget's persistent conversation history. */
internal data class WidgetChatMessage(
    val fromUser: Boolean,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val updatedWidget: Boolean = false,
    val toolLabels: List<String> = emptyList()
)

/** A curated built-in Today AI widget with a pre-built HTML template and JSON schema. */
internal data class BuiltInWidget(
    val id: String,
    val name: String,
    val subtitle: String,
    val defaultSpec: TodayWidgetSpec,
    val dataSchema: String,
    val templateHtml: String,
    val sampleDataJson: String
)

internal object BuiltInWidgets {
    const val MAIL_SUMMARY = "mail_summary"
    const val DAY_MOMENTUM = "day_momentum"
    const val FEED_DIGEST = "feed_digest"
    const val ACTION_PLANNER = "action_planner"

    private val MAIL_SCHEMA = """
        {
          "headline": "string (short summary of inbox state, e.g. '2 emails need action')",
          "summary": "string (1 concise sentence)",
          "counts": { "action": 0, "updates": 0, "low": 0 },
          "actionNeeded": [
            { "sender": "string", "subject": "string", "takeaway": "string", "time": "string", "askPrompt": "string" }
          ],
          "updates": [
            { "sender": "string", "subject": "string", "takeaway": "string", "time": "string" }
          ],
          "lowPriority": [
            { "sender": "string", "subject": "string", "takeaway": "string" }
          ],
          "actions": [
            { "label": "string", "prompt": "string" }
          ]
        }
    """.trimIndent()

    private val MAIL_TEMPLATE = """
        <style>
          .m-wrap { display: flex; flex-direction: column; gap: 10px; }
          .m-head { display: flex; flex-direction: column; gap: 3px; }
          .m-title { font-size: 15px; font-weight: 650; color: var(--text); }
          .m-sub { font-size: 13px; color: var(--muted); }
          .m-counts { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; }
          .m-pill {
            background: var(--surface); border: 1px solid var(--border);
            border-radius: 12px; padding: 8px 10px; text-align: center;
          }
          .m-pill-num { font-size: 17px; font-weight: 700; color: var(--text); }
          .m-pill-num.act { color: var(--danger); }
          .m-pill-num.upd { color: var(--accent-ink); }
          .m-pill-lbl { font-size: 11px; color: var(--muted); margin-top: 1px; }
          .m-sec { display: flex; flex-direction: column; gap: 6px; }
          .m-sec-lbl {
            font-size: 10.5px; font-weight: 700; letter-spacing: 0.08em;
            text-transform: uppercase; color: var(--muted);
          }
          .m-sec-lbl.act { color: var(--danger); }
          .m-card {
            background: var(--surface); border: 1px solid var(--border);
            border-radius: 12px; padding: 9px 11px; display: flex; flex-direction: column; gap: 3px;
          }
          .m-card.act { border-left: 3px solid var(--danger); }
          .m-row { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
          .m-sender { font-size: 12px; font-weight: 650; color: var(--accent-ink); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
          .m-time { font-size: 11px; color: var(--muted); white-space: nowrap; }
          .m-subj { font-size: 13.5px; font-weight: 600; color: var(--text); }
          .m-take { font-size: 12.5px; color: var(--muted); line-height: 1.4; }
          .m-chips { display: flex; flex-wrap: wrap; gap: 6px; padding-top: 4px; }
          .m-chip {
            border: 1px solid var(--border); background: var(--surface-raised); color: var(--text);
            font-size: 12px; font-weight: 500; border-radius: 999px; padding: 5px 11px; cursor: pointer;
          }
          .m-details summary {
            font-size: 12px; font-weight: 600; color: var(--muted); cursor: pointer;
            padding: 4px 2px; list-style: none;
          }
          .m-details[open] summary { margin-bottom: 6px; }
          .m-empty { font-size: 13px; color: var(--muted); padding: 4px 0; }
        </style>
        <div id="m-root" class="m-wrap"></div>
        <script>
          window.renderWidget = function(data) {
            var root = document.getElementById('m-root');
            if (!root) return;
            root.innerHTML = '';
            data = data || {};
            function el(tag, cls, txt) {
              var n = document.createElement(tag);
              if (cls) n.className = cls;
              if (txt !== undefined && txt !== null) n.textContent = String(txt);
              return n;
            }
            var act = Array.isArray(data.actionNeeded) ? data.actionNeeded : [];
            var upd = Array.isArray(data.updates) ? data.updates : [];
            var low = Array.isArray(data.lowPriority) ? data.lowPriority : [];
            var counts = data.counts || { action: act.length, updates: upd.length, low: low.length };

            if (data.headline || data.summary) {
              var h = el('div', 'm-head');
              if (data.headline) h.appendChild(el('div', 'm-title', data.headline));
              if (data.summary) h.appendChild(el('div', 'm-sub', data.summary));
              root.appendChild(h);
            }

            var bar = el('div', 'm-counts');
            [
              { n: counts.action !== undefined ? counts.action : act.length, l: 'Action', c: 'act' },
              { n: counts.updates !== undefined ? counts.updates : upd.length, l: 'Updates', c: 'upd' },
              { n: counts.low !== undefined ? counts.low : low.length, l: 'Low', c: '' }
            ].forEach(function(p) {
              var box = el('div', 'm-pill');
              box.appendChild(el('div', 'm-pill-num ' + p.c, p.n));
              box.appendChild(el('div', 'm-pill-lbl', p.l));
              bar.appendChild(box);
            });
            root.appendChild(bar);

            function renderItem(item, isAction) {
              var c = el('div', isAction ? 'm-card act' : 'm-card');
              var row = el('div', 'm-row');
              row.appendChild(el('div', 'm-sender', item.sender || 'Unknown'));
              if (item.time) row.appendChild(el('div', 'm-time', item.time));
              c.appendChild(row);
              if (item.subject) c.appendChild(el('div', 'm-subj', item.subject));
              if (item.takeaway) c.appendChild(el('div', 'm-take', item.takeaway));
              if (window.__WIDGET_TALKABLE__ && isAction) {
                var chips = el('div', 'm-chips');
                var btn = el('button', 'm-chip', 'Add task');
                btn.type = 'button';
                btn.onclick = function() {
                  window.askWidget(item.askPrompt || ('Create a DayMark task for the email "' + (item.subject || '') + '" from ' + (item.sender || 'sender') + '.'));
                };
                chips.appendChild(btn);
                c.appendChild(chips);
              }
              return c;
            }

            if (act.length) {
              var s = el('div', 'm-sec');
              s.appendChild(el('div', 'm-sec-lbl act', 'Action needed'));
              act.forEach(function(it) { s.appendChild(renderItem(it, true)); });
              root.appendChild(s);
            }
            if (upd.length) {
              var s2 = el('div', 'm-sec');
              s2.appendChild(el('div', 'm-sec-lbl', 'Updates'));
              upd.forEach(function(it) { s2.appendChild(renderItem(it, false)); });
              root.appendChild(s2);
            }
            if (low.length) {
              var det = el('details', 'm-details');
              det.appendChild(el('summary', '', 'Low priority (' + low.length + ') ▸'));
              var list = el('div', 'm-sec');
              low.forEach(function(it) { list.appendChild(renderItem(it, false)); });
              det.appendChild(list);
              root.appendChild(det);
            }
            if (!act.length && !upd.length && !low.length) {
              root.appendChild(el('div', 'm-empty', 'Inbox looks quiet right now.'));
            }
            var actions = Array.isArray(data.actions) ? data.actions : [];
            if (window.__WIDGET_TALKABLE__ && actions.length) {
              var ab = el('div', 'm-chips');
              actions.forEach(function(a) {
                var lbl = typeof a === 'string' ? a : (a.label || a.prompt || '');
                var pr = typeof a === 'string' ? a : (a.prompt || a.label || '');
                if (!lbl) return;
                var b = el('button', 'm-chip', lbl);
                b.type = 'button';
                b.onclick = function() { window.askWidget(pr); };
                ab.appendChild(b);
              });
              root.appendChild(ab);
            }
            if (window.__reportHeight) window.__reportHeight();
          };
        </script>
    """.trimIndent()

    private val MOMENTUM_SCHEMA = """
        {
          "headline": "string (short pacing headline)",
          "summary": "string (1 calm sentence on today's rhythm)",
          "progressPercent": 0,
          "completedCount": 0,
          "totalCount": 0,
          "overdueCount": 0,
          "habitsDone": 0,
          "habitsTotal": 0,
          "nextAnchor": { "title": "string", "time": "string", "duration": "string" },
          "nextStep": "string (one gentle suggested next action)",
          "actions": [
            { "label": "string", "prompt": "string" }
          ]
        }
    """.trimIndent()

    private val MOMENTUM_TEMPLATE = """
        <style>
          .dm-wrap { display: flex; flex-direction: column; gap: 11px; }
          .dm-top { display: flex; align-items: center; gap: 14px; }
          .dm-ring { position: relative; width: 64px; height: 64px; flex-shrink: 0; }
          .dm-ring svg { width: 64px; height: 64px; transform: rotate(-90deg); }
          .dm-ring-pct {
            position: absolute; inset: 0; display: flex; align-items: center; justify-content: center;
            font-size: 14px; font-weight: 700; color: var(--text);
          }
          .dm-head { display: flex; flex-direction: column; gap: 3px; min-width: 0; }
          .dm-title { font-size: 15px; font-weight: 650; color: var(--text); }
          .dm-sub { font-size: 13px; color: var(--muted); line-height: 1.4; }
          .dm-stats { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; }
          .dm-stat {
            background: var(--surface); border: 1px solid var(--border);
            border-radius: 12px; padding: 8px 10px;
          }
          .dm-stat-v { font-size: 15px; font-weight: 700; color: var(--accent-ink); }
          .dm-stat-v.warn { color: var(--danger); }
          .dm-stat-l { font-size: 11px; color: var(--muted); margin-top: 1px; }
          .dm-card {
            background: var(--surface); border: 1px solid var(--border);
            border-radius: 12px; padding: 10px 12px; display: flex; flex-direction: column; gap: 3px;
          }
          .dm-lbl { font-size: 10.5px; font-weight: 700; letter-spacing: 0.08em; text-transform: uppercase; color: var(--muted); }
          .dm-val { font-size: 13.5px; font-weight: 600; color: var(--text); }
          .dm-meta { font-size: 12px; color: var(--muted); }
          .dm-chips { display: flex; flex-wrap: wrap; gap: 6px; }
          .dm-chip {
            border: 1px solid var(--border); background: var(--surface-raised); color: var(--text);
            font-size: 12px; font-weight: 500; border-radius: 999px; padding: 5px 11px; cursor: pointer;
          }
        </style>
        <div id="dm-root" class="dm-wrap"></div>
        <script>
          window.renderWidget = function(data) {
            var root = document.getElementById('dm-root');
            if (!root) return;
            root.innerHTML = '';
            data = data || {};
            function el(tag, cls, txt) {
              var n = document.createElement(tag);
              if (cls) n.className = cls;
              if (txt !== undefined && txt !== null) n.textContent = String(txt);
              return n;
            }
            var pct = Math.max(0, Math.min(100, Number(data.progressPercent || 0)));
            var r = 26, c = 2 * Math.PI * r;
            var dash = (c * (1 - pct / 100)).toFixed(1);

            var top = el('div', 'dm-top');
            var ring = el('div', 'dm-ring');
            ring.innerHTML = '<svg viewBox="0 0 64 64"><circle cx="32" cy="32" r="26" fill="none" stroke="var(--surface-raised)" stroke-width="6"/><circle cx="32" cy="32" r="26" fill="none" stroke="var(--accent)" stroke-width="6" stroke-linecap="round" stroke-dasharray="' + c.toFixed(1) + '" stroke-dashoffset="' + dash + '"/></svg>';
            ring.appendChild(el('div', 'dm-ring-pct', Math.round(pct) + '%'));
            top.appendChild(ring);

            var head = el('div', 'dm-head');
            head.appendChild(el('div', 'dm-title', data.headline || 'Today at a glance'));
            if (data.summary) head.appendChild(el('div', 'dm-sub', data.summary));
            top.appendChild(head);
            root.appendChild(top);

            var stats = el('div', 'dm-stats');
            var done = Number(data.completedCount || 0), total = Number(data.totalCount || 0);
            var overdue = Number(data.overdueCount || 0);
            var hDone = Number(data.habitsDone || 0), hTot = Number(data.habitsTotal || 0);
            [
              { v: done + '/' + total, l: 'Tasks done', cls: '' },
              { v: String(overdue), l: 'Overdue', cls: overdue > 0 ? 'warn' : '' },
              { v: hDone + '/' + hTot, l: 'Habits', cls: '' }
            ].forEach(function(st) {
              var box = el('div', 'dm-stat');
              box.appendChild(el('div', 'dm-stat-v ' + st.cls, st.v));
              box.appendChild(el('div', 'dm-stat-l', st.l));
              stats.appendChild(box);
            });
            root.appendChild(stats);

            if (data.nextAnchor && data.nextAnchor.title) {
              var card = el('div', 'dm-card');
              card.appendChild(el('div', 'dm-lbl', 'Next anchor'));
              card.appendChild(el('div', 'dm-val', data.nextAnchor.title));
              var m = [data.nextAnchor.time, data.nextAnchor.duration].filter(Boolean).join(' · ');
              if (m) card.appendChild(el('div', 'dm-meta', m));
              root.appendChild(card);
            }

            if (data.nextStep) {
              var ns = el('div', 'dm-card');
              ns.appendChild(el('div', 'dm-lbl', 'Suggested next step'));
              ns.appendChild(el('div', 'dm-meta', data.nextStep));
              root.appendChild(ns);
            }

            var actions = Array.isArray(data.actions) ? data.actions : [];
            if (window.__WIDGET_TALKABLE__ && actions.length) {
              var ab = el('div', 'dm-chips');
              actions.forEach(function(a) {
                var lbl = typeof a === 'string' ? a : (a.label || a.prompt || '');
                var pr = typeof a === 'string' ? a : (a.prompt || a.label || '');
                if (!lbl) return;
                var b = el('button', 'dm-chip', lbl);
                b.type = 'button';
                b.onclick = function() { window.askWidget(pr); };
                ab.appendChild(b);
              });
              root.appendChild(ab);
            }
            if (window.__reportHeight) window.__reportHeight();
          };
        </script>
    """.trimIndent()

    private val FEED_SCHEMA = """
        {
          "headline": "string (short digest title)",
          "summary": "string (1 sentence overview of today's reads)",
          "items": [
            { "title": "string", "source": "string", "takeaway": "string", "published": "string", "url": "string" }
          ]
        }
    """.trimIndent()

    private val FEED_TEMPLATE = """
        <style>
          .f-wrap { display: flex; flex-direction: column; gap: 10px; }
          .f-head { display: flex; flex-direction: column; gap: 3px; }
          .f-title { font-size: 15px; font-weight: 650; color: var(--text); }
          .f-sub { font-size: 13px; color: var(--muted); }
          .f-list { display: flex; flex-direction: column; gap: 7px; }
          .f-card {
            background: var(--surface); border: 1px solid var(--border);
            border-radius: 12px; padding: 9px 11px; display: flex; flex-direction: column; gap: 4px;
          }
          .f-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
          .f-badge {
            font-size: 10.5px; font-weight: 650; padding: 2px 7px; border-radius: 999px;
            background: var(--accent-soft); color: var(--accent-ink); white-space: nowrap;
          }
          .f-time { font-size: 11px; color: var(--muted); white-space: nowrap; }
          .f-link { font-size: 13.5px; font-weight: 600; color: var(--text); line-height: 1.35; }
          .f-take { font-size: 12.5px; color: var(--muted); line-height: 1.4; }
          .f-empty { font-size: 13px; color: var(--muted); padding: 4px 0; }
        </style>
        <div id="f-root" class="f-wrap"></div>
        <script>
          window.renderWidget = function(data) {
            var root = document.getElementById('f-root');
            if (!root) return;
            root.innerHTML = '';
            data = data || {};
            function el(tag, cls, txt) {
              var n = document.createElement(tag);
              if (cls) n.className = cls;
              if (txt !== undefined && txt !== null) n.textContent = String(txt);
              return n;
            }
            if (data.headline || data.summary) {
              var h = el('div', 'f-head');
              if (data.headline) h.appendChild(el('div', 'f-title', data.headline));
              if (data.summary) h.appendChild(el('div', 'f-sub', data.summary));
              root.appendChild(h);
            }
            var items = Array.isArray(data.items) ? data.items : [];
            if (!items.length) {
              root.appendChild(el('div', 'f-empty', 'Add RSS, Atom, or JSON feeds in widget settings to populate this digest.'));
            } else {
              var list = el('div', 'f-list');
              items.forEach(function(it) {
                var card = el('div', 'f-card');
                var top = el('div', 'f-top');
                if (it.source) top.appendChild(el('span', 'f-badge', it.source));
                if (it.published) top.appendChild(el('span', 'f-time', it.published));
                if (top.childElementCount) card.appendChild(top);
                if (it.url) {
                  var a = el('a', 'f-link', it.title || it.url);
                  a.href = it.url;
                  card.appendChild(a);
                } else {
                  card.appendChild(el('div', 'f-link', it.title || 'Untitled'));
                }
                if (it.takeaway) card.appendChild(el('div', 'f-take', it.takeaway));
                list.appendChild(card);
              });
              root.appendChild(list);
            }
            if (window.__reportHeight) window.__reportHeight();
          };
        </script>
    """.trimIndent()

    private val ACTION_PLANNER_SCHEMA = """
        {
          "headline": "string (short focus headline)",
          "summary": "string (1 sentence synthesis across sources)",
          "priorities": [
            { "title": "string", "tag": "string", "reason": "string", "askPrompt": "string" }
          ],
          "quickWins": ["string"],
          "headsUp": "string (optional conflict, deadline, or waiting reply)",
          "actions": [
            { "label": "string", "prompt": "string" }
          ]
        }
    """.trimIndent()

    private val ACTION_PLANNER_TEMPLATE = """
        <style>
          .ap-wrap { display: flex; flex-direction: column; gap: 10px; }
          .ap-title { font-size: 15px; font-weight: 650; color: var(--text); }
          .ap-sub { font-size: 13px; color: var(--muted); margin-top: 2px; }
          .ap-sec { display: flex; flex-direction: column; gap: 6px; }
          .ap-lbl { font-size: 10.5px; font-weight: 700; letter-spacing: 0.08em; text-transform: uppercase; color: var(--muted); }
          .ap-item {
            background: var(--surface); border: 1px solid var(--border);
            border-radius: 12px; padding: 9px 11px; display: flex; flex-direction: column; gap: 4px;
          }
          .ap-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
          .ap-num {
            width: 20px; height: 20px; border-radius: 999px; background: var(--accent-soft);
            color: var(--accent-ink); font-size: 11px; font-weight: 700;
            display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0;
          }
          .ap-it-title { font-size: 13.5px; font-weight: 600; color: var(--text); flex: 1; }
          .ap-tag {
            font-size: 10.5px; font-weight: 600; padding: 2px 7px; border-radius: 999px;
            background: var(--surface-raised); color: var(--muted); white-space: nowrap;
          }
          .ap-reason { font-size: 12.5px; color: var(--muted); line-height: 1.4; }
          .ap-win {
            font-size: 13px; color: var(--text); padding: 6px 10px;
            background: var(--surface); border: 1px solid var(--border); border-radius: 10px;
          }
          .ap-note {
            font-size: 12.5px; color: var(--amber); background: var(--surface);
            border: 1px solid var(--border); border-radius: 12px; padding: 8px 11px;
          }
          .ap-chips { display: flex; flex-wrap: wrap; gap: 6px; padding-top: 2px; }
          .ap-chip {
            border: 1px solid var(--border); background: var(--surface-raised); color: var(--text);
            font-size: 12px; font-weight: 500; border-radius: 999px; padding: 5px 11px; cursor: pointer;
          }
        </style>
        <div id="ap-root" class="ap-wrap"></div>
        <script>
          window.renderWidget = function(data) {
            var root = document.getElementById('ap-root');
            if (!root) return;
            root.innerHTML = '';
            data = data || {};
            function el(tag, cls, txt) {
              var n = document.createElement(tag);
              if (cls) n.className = cls;
              if (txt !== undefined && txt !== null) n.textContent = String(txt);
              return n;
            }
            if (data.headline || data.summary) {
              var h = el('div', '');
              if (data.headline) h.appendChild(el('div', 'ap-title', data.headline));
              if (data.summary) h.appendChild(el('div', 'ap-sub', data.summary));
              root.appendChild(h);
            }
            var prios = Array.isArray(data.priorities) ? data.priorities : [];
            if (prios.length) {
              var s = el('div', 'ap-sec');
              s.appendChild(el('div', 'ap-lbl', 'Top priorities'));
              prios.forEach(function(p, idx) {
                var box = el('div', 'ap-item');
                var row = el('div', 'ap-row');
                row.appendChild(el('span', 'ap-num', idx + 1));
                row.appendChild(el('div', 'ap-it-title', p.title || 'Action'));
                if (p.tag) row.appendChild(el('span', 'ap-tag', p.tag));
                box.appendChild(row);
                if (p.reason) box.appendChild(el('div', 'ap-reason', p.reason));
                if (window.__WIDGET_TALKABLE__ && p.askPrompt) {
                  var ch = el('div', 'ap-chips');
                  var b = el('button', 'ap-chip', 'Take action');
                  b.type = 'button';
                  b.onclick = function() { window.askWidget(p.askPrompt); };
                  ch.appendChild(b);
                  box.appendChild(ch);
                }
                s.appendChild(box);
              });
              root.appendChild(s);
            }
            var wins = Array.isArray(data.quickWins) ? data.quickWins : [];
            if (wins.length) {
              var ws = el('div', 'ap-sec');
              ws.appendChild(el('div', 'ap-lbl', 'Quick wins'));
              wins.forEach(function(w) { ws.appendChild(el('div', 'ap-win', '• ' + w)); });
              root.appendChild(ws);
            }
            if (data.headsUp) {
              root.appendChild(el('div', 'ap-note', 'Heads-up: ' + data.headsUp));
            }
            var actions = Array.isArray(data.actions) ? data.actions : [];
            if (window.__WIDGET_TALKABLE__ && actions.length) {
              var ab = el('div', 'ap-chips');
              actions.forEach(function(a) {
                var lbl = typeof a === 'string' ? a : (a.label || a.prompt || '');
                var pr = typeof a === 'string' ? a : (a.prompt || a.label || '');
                if (!lbl) return;
                var b = el('button', 'ap-chip', lbl);
                b.type = 'button';
                b.onclick = function() { window.askWidget(pr); };
                ab.appendChild(b);
              });
              root.appendChild(ab);
            }
            if (window.__reportHeight) window.__reportHeight();
          };
        </script>
    """.trimIndent()

    val ALL: List<BuiltInWidget> = listOf(
        BuiltInWidget(
            id = MAIL_SUMMARY,
            name = "Daily Mail Summary",
            subtitle = "Groups Gmail & mail alerts into Action Needed, Updates, and Low Priority",
            defaultSpec = TodayWidgetSpec(
                templateId = MAIL_SUMMARY,
                title = "Mail Summary",
                prompt = "Group recent emails and mail alerts into Action Needed, Updates, and Low Priority with sender, subject, and concise takeaway.",
                interaction = WidgetInteraction.TALKABLE,
                refresh = WidgetRefresh.DAILY,
                includeNotifications = true,
                notificationFilter = "mail",
                includeGmail = true,
                gmailQuery = "newer_than:1d",
                dataSchema = MAIL_SCHEMA
            ),
            dataSchema = MAIL_SCHEMA,
            templateHtml = MAIL_TEMPLATE,
            sampleDataJson = """{"headline":"Ready for your mail","summary":"Connect Gmail or notification access, then tap refresh to triage recent emails.","counts":{"action":0,"updates":0,"low":0},"actionNeeded":[],"updates":[],"lowPriority":[],"actions":[{"label":"Check unread mail","prompt":"Search my unread emails and tell me what needs action."}]}"""
        ),
        BuiltInWidget(
            id = DAY_MOMENTUM,
            name = "Day Momentum",
            subtitle = "Live progress ring, next timed anchor, overdue count, and suggested next step",
            defaultSpec = TodayWidgetSpec(
                templateId = DAY_MOMENTUM,
                title = "Day Momentum",
                prompt = "Summarize today's progress, completion percentage, overdue count, habits done, next timed anchor, and one calm next step.",
                interaction = WidgetInteraction.TALKABLE,
                refresh = WidgetRefresh.ON_OPEN,
                includeDaymark = true,
                dataSchema = MOMENTUM_SCHEMA
            ),
            dataSchema = MOMENTUM_SCHEMA,
            templateHtml = MOMENTUM_TEMPLATE,
            sampleDataJson = """{"headline":"Today at a glance","summary":"Tap refresh to calculate your live progress and next anchor.","progressPercent":0,"completedCount":0,"totalCount":0,"overdueCount":0,"habitsDone":0,"habitsTotal":0,"nextStep":"Refresh to see a suggested next step.","actions":[{"label":"Reschedule overdue","prompt":"Review my overdue tasks and help me reschedule them."}]}"""
        ),
        BuiltInWidget(
            id = FEED_DIGEST,
            name = "Daily Feed Digest",
            subtitle = "Crisp headlines, source tags, and one-line takeaways from your RSS, Atom, or JSON feeds",
            defaultSpec = TodayWidgetSpec(
                templateId = FEED_DIGEST,
                title = "Feed Digest",
                prompt = "Summarize the latest items from my subscribed feeds into crisp headlines with source tags, one-line takeaways, and links.",
                interaction = WidgetInteraction.STATIC,
                refresh = WidgetRefresh.DAILY,
                feeds = emptyList(),
                dataSchema = FEED_SCHEMA
            ),
            dataSchema = FEED_SCHEMA,
            templateHtml = FEED_TEMPLATE,
            sampleDataJson = """{"headline":"Feed Digest","summary":"Add one or more RSS, Atom, or JSON feeds, then refresh.","items":[]}"""
        ),
        BuiltInWidget(
            id = ACTION_PLANNER,
            name = "Smart Action Plan",
            subtitle = "Prioritizes tasks, emails, and MCP tools into top actions you can add straight to DayMark",
            defaultSpec = TodayWidgetSpec(
                templateId = ACTION_PLANNER,
                title = "Action Plan",
                prompt = "Synthesize my agenda, inbox, and connected tools into 2-4 top priorities, quick wins, and any deadline heads-up.",
                interaction = WidgetInteraction.TALKABLE,
                refresh = WidgetRefresh.DAILY,
                includeDaymark = true,
                includeGmail = true,
                gmailQuery = "newer_than:1d",
                dataSchema = ACTION_PLANNER_SCHEMA
            ),
            dataSchema = ACTION_PLANNER_SCHEMA,
            templateHtml = ACTION_PLANNER_TEMPLATE,
            sampleDataJson = """{"headline":"Action Plan","summary":"Tap refresh to pull your top priorities across DayMark and connected sources.","priorities":[],"quickWins":[],"actions":[{"label":"Create top tasks","prompt":"Review my day and suggest or create tasks for anything missing."}]}"""
        )
    )

    fun byId(id: String?): BuiltInWidget? = ALL.firstOrNull { it.id == id }
}

/**
 * File-backed storage for Today AI widgets under `filesDir/today-widgets/<id>/`.
 * Each widget folder keeps `meta.json`, `template.html`, `data.json`, `preview.html`, and `chat.json`.
 */
internal object TodayWidgetStore {
    private const val DIR_NAME = "today-widgets"
    private const val META_FILE = "meta.json"
    private const val TEMPLATE_FILE = "template.html"
    private const val DATA_FILE = "data.json"
    private const val PREVIEW_FILE = "preview.html"
    private const val CHAT_FILE = "chat.json"

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Bumped on every store mutation so Compose UI re-reads the widget list and previews. */
    var version by mutableStateOf(0)
        private set

    private fun rootDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    private fun safeId(id: String): String =
        id.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "widget" }

    private fun widgetDir(context: Context, id: String): File =
        File(rootDir(context), safeId(id))

    private fun bumpVersion() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            version++
        } else {
            mainHandler.post { version++ }
        }
    }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun readOptional(file: File): String? =
        if (file.isFile) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null

    /** Ensures the storage root exists. Safe to call repeatedly. */
    fun load(context: Context) {
        synchronized(lock) {
            rootDir(context)
        }
    }

    /** Returns all saved widgets sorted by [TodayWidgetSpec.order] then title. */
    fun list(context: Context): List<TodayWidgetSpec> = synchronized(lock) {
        val dirs = rootDir(context).listFiles()?.filter { it.isDirectory } ?: return emptyList()
        dirs.mapNotNull { dir ->
            readOptional(File(dir, META_FILE))?.let(::decodeSpec)
        }.sortedWith(compareBy<TodayWidgetSpec>({ it.order }, { it.title.lowercase(Locale.ROOT) }))
    }

    /** Returns saved widgets enabled on Today sorted by [TodayWidgetSpec.order] then title. */
    fun listOnToday(context: Context): List<TodayWidgetSpec> = list(context).filter { it.onToday }

    /** Returns the widget spec for [id], or null if missing/corrupt. */
    fun get(context: Context, id: String): TodayWidgetSpec? = synchronized(lock) {
        readOptional(File(widgetDir(context, id), META_FILE))?.let(::decodeSpec)
    }

    /** Inserts or updates [spec]'s metadata on disk and bumps [version]. */
    fun upsert(context: Context, spec: TodayWidgetSpec) {
        synchronized(lock) {
            val dir = widgetDir(context, spec.id).apply { mkdirs() }
            writeAtomic(File(dir, META_FILE), encodeSpec(spec).toString())
        }
        bumpVersion()
    }

    /** Updates whether widget [id] is shown on Today and bumps [version]. */
    fun setOnToday(context: Context, id: String, onToday: Boolean) {
        val changed = synchronized(lock) {
            val metaFile = File(widgetDir(context, id), META_FILE)
            val current = readOptional(metaFile)?.let(::decodeSpec) ?: return@synchronized false
            if (current.onToday == onToday) return@synchronized false
            writeAtomic(metaFile, encodeSpec(current.copy(onToday = onToday)).toString())
            true
        }
        if (changed) bumpVersion()
    }

    /** Updates `order` for widgets in [orderedIds], preserving remaining widgets after them, and bumps [version]. */
    fun reorder(context: Context, orderedIds: List<String>) {
        val changed = synchronized(lock) {
            val all = list(context)
            if (all.isEmpty()) return@synchronized false
            val presentIds = all.mapTo(HashSet(all.size)) { it.id }
            val orderById = HashMap<String, Int>(all.size)
            var nextOrder = 0
            orderedIds.forEach { id ->
                if (id in presentIds && id !in orderById) {
                    orderById[id] = nextOrder++
                }
            }
            all.forEach { spec ->
                if (spec.id !in orderById) {
                    orderById[spec.id] = nextOrder++
                }
            }
            var anyChanged = false
            all.forEach { spec ->
                val targetOrder = orderById[spec.id] ?: spec.order
                if (spec.order != targetOrder) {
                    val metaFile = File(widgetDir(context, spec.id), META_FILE)
                    writeAtomic(metaFile, encodeSpec(spec.copy(order = targetOrder)).toString())
                    anyChanged = true
                }
            }
            anyChanged
        }
        if (changed) bumpVersion()
    }

    /** Deletes a widget folder and all its cached artifacts. */
    fun delete(context: Context, id: String) {
        synchronized(lock) {
            widgetDir(context, id).deleteRecursively()
        }
        bumpVersion()
    }

    fun readTemplate(context: Context, id: String): String? = synchronized(lock) {
        readOptional(File(widgetDir(context, id), TEMPLATE_FILE))
    }

    /** Saves [templateHtml] and updates [TodayWidgetSpec.dataSchema] if [schema] is non-blank. */
    fun saveTemplate(context: Context, id: String, templateHtml: String, schema: String) {
        synchronized(lock) {
            val dir = widgetDir(context, id).apply { mkdirs() }
            writeAtomic(File(dir, TEMPLATE_FILE), templateHtml)
            val metaFile = File(dir, META_FILE)
            val current = readOptional(metaFile)?.let(::decodeSpec)
            if (current != null && schema.isNotBlank() && current.dataSchema != schema) {
                writeAtomic(metaFile, encodeSpec(current.copy(dataSchema = schema)).toString())
            }
        }
        bumpVersion()
    }

    fun readData(context: Context, id: String): String? = synchronized(lock) {
        readOptional(File(widgetDir(context, id), DATA_FILE))
    }

    private fun resolveTemplateLocked(dir: File, spec: TodayWidgetSpec?): String =
        BuiltInWidgets.byId(spec?.templateId)?.templateHtml
            ?: readOptional(File(dir, TEMPLATE_FILE))
            ?: TodayWidgetSkill.FALLBACK_TEMPLATE

    /** Persists [dataJson], rebuilds `preview.html` for the active theme, and bumps [version]. */
    fun saveDataAndPreview(context: Context, id: String, dataJson: String, light: Boolean, accent: Accent) {
        synchronized(lock) {
            val dir = widgetDir(context, id).apply { mkdirs() }
            writeAtomic(File(dir, DATA_FILE), dataJson)
            val spec = readOptional(File(dir, META_FILE))?.let(::decodeSpec)
            val template = resolveTemplateLocked(dir, spec)
            val talkable = spec?.interaction == WidgetInteraction.TALKABLE
            val preview = TodayWidgetSkill.buildPreviewHtml(
                templateHtml = template,
                dataJson = dataJson,
                themeCss = TodayWidgetSkill.themeCss(light, accent),
                talkable = talkable
            )
            writeAtomic(File(dir, PREVIEW_FILE), preview)
        }
        bumpVersion()
        runCatching { AiHomeWidgetProvider.refresh(context) }
    }

    fun readPreviewHtml(context: Context, id: String): String? = synchronized(lock) {
        readOptional(File(widgetDir(context, id), PREVIEW_FILE))
    }

    /** Rebuilds `preview.html` from built-in or saved template and `data.json`, or returns null if no data yet. */
    fun rebuildPreview(context: Context, id: String, light: Boolean, accent: Accent): String? {
        val html = synchronized(lock) {
            val dir = widgetDir(context, id)
            val spec = readOptional(File(dir, META_FILE))?.let(::decodeSpec)
            val data = readOptional(File(dir, DATA_FILE))
                ?: BuiltInWidgets.byId(spec?.templateId)?.sampleDataJson
                ?: return@synchronized null
            val template = resolveTemplateLocked(dir, spec)
            val talkable = spec?.interaction == WidgetInteraction.TALKABLE
            val preview = TodayWidgetSkill.buildPreviewHtml(
                templateHtml = template,
                dataJson = data,
                themeCss = TodayWidgetSkill.themeCss(light, accent),
                talkable = talkable
            )
            writeAtomic(File(dir, PREVIEW_FILE), preview)
            preview
        }
        if (html != null) bumpVersion()
        return html
    }

    /**
     * Persists measured WebView height quietly without bumping [version] so live resize callbacks
     * do not trigger unnecessary list recompositions.
     */
    fun updateHeight(context: Context, id: String, heightDp: Int) {
        val clamped = heightDp.coerceIn(64, 960)
        synchronized(lock) {
            val metaFile = File(widgetDir(context, id), META_FILE)
            val current = readOptional(metaFile)?.let(::decodeSpec) ?: return
            if (kotlin.math.abs(current.pinnedHeightDp - clamped) <= 2) return
            writeAtomic(metaFile, encodeSpec(current.copy(pinnedHeightDp = clamped)).toString())
        }
    }

    fun loadChat(context: Context, id: String): List<WidgetChatMessage> = synchronized(lock) {
        val raw = readOptional(File(widgetDir(context, id), CHAT_FILE)) ?: return emptyList()
        runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val labelsArr = obj.optJSONArray("toolLabels")
                val labels = if (labelsArr == null) {
                    emptyList()
                } else {
                    buildList(labelsArr.length()) {
                        for (j in 0 until labelsArr.length()) {
                            val label = labelsArr.optString(j, "").trim()
                            if (label.isNotEmpty()) add(label)
                        }
                    }
                }
                WidgetChatMessage(
                    fromUser = obj.optBoolean("fromUser", false),
                    text = obj.optString("text", ""),
                    timestamp = obj.optLong("timestamp", 0L),
                    updatedWidget = obj.optBoolean("updatedWidget", false),
                    toolLabels = labels
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveChat(context: Context, id: String, messages: List<WidgetChatMessage>) {
        synchronized(lock) {
            val dir = widgetDir(context, id).apply { mkdirs() }
            val arr = JSONArray()
            messages.forEach { msg ->
                val labelsArr = JSONArray()
                msg.toolLabels.forEach { labelsArr.put(it) }
                arr.put(
                    JSONObject()
                        .put("fromUser", msg.fromUser)
                        .put("text", msg.text)
                        .put("timestamp", msg.timestamp)
                        .put("updatedWidget", msg.updatedWidget)
                        .put("toolLabels", labelsArr)
                )
            }
            writeAtomic(File(dir, CHAT_FILE), arr.toString())
        }
        bumpVersion()
    }

    fun clearChat(context: Context, id: String) {
        synchronized(lock) {
            File(widgetDir(context, id), CHAT_FILE).delete()
        }
        bumpVersion()
    }

    private fun encodeSpec(spec: TodayWidgetSpec): JSONObject {
        val feedsJson = JSONArray()
        spec.feeds.forEach { feed ->
            feedsJson.put(JSONObject().put("label", feed.label).put("url", feed.url))
        }
        val mcpIdsJson = JSONArray()
        spec.mcpServerIds.forEach { mcpIdsJson.put(it) }
        val mcpCallsJson = JSONArray()
        spec.mcpRefreshCalls.forEach { call ->
            mcpCallsJson.put(
                JSONObject()
                    .put("serverId", call.serverId)
                    .put("toolName", call.toolName)
                    .put("argumentsJson", call.argumentsJson)
            )
        }
        return JSONObject()
            .put("id", spec.id)
            .put("templateId", spec.templateId)
            .put("title", spec.title)
            .put("prompt", spec.prompt)
            .put("interaction", spec.interaction.name)
            .put("refresh", spec.refresh.name)
            .put("includeDaymark", spec.includeDaymark)
            .put("includeNotifications", spec.includeNotifications)
            .put("notificationFilter", spec.notificationFilter)
            .put("includeGmail", spec.includeGmail)
            .put("gmailQuery", spec.gmailQuery)
            .put("mcpServerIds", mcpIdsJson)
            .put("mcpRefreshCalls", mcpCallsJson)
            .put("feeds", feedsJson)
            .put("manualContext", spec.manualContext)
            .put("dataSchema", spec.dataSchema)
            .put("lastUpdatedAt", spec.lastUpdatedAt)
            .put("lastUpdatedDay", spec.lastUpdatedDay)
            .put("lastError", spec.lastError ?: JSONObject.NULL)
            .put("pinnedHeightDp", spec.pinnedHeightDp)
            .put("order", spec.order)
            .put("onToday", spec.onToday)
    }

    private fun decodeSpec(raw: String): TodayWidgetSpec? = runCatching {
        val obj = JSONObject(raw)
        val feedsArr = obj.optJSONArray("feeds") ?: JSONArray()
        val feeds = buildList {
            for (i in 0 until feedsArr.length()) {
                val item = feedsArr.optJSONObject(i) ?: continue
                val url = item.optString("url", "").trim()
                if (url.isNotEmpty()) {
                    add(WidgetFeedSource(item.optString("label", ""), url))
                }
            }
        }
        val mcpIdsArr = obj.optJSONArray("mcpServerIds") ?: JSONArray()
        val mcpServerIds = buildList {
            for (i in 0 until mcpIdsArr.length()) {
                val sid = mcpIdsArr.optString(i, "").trim()
                if (sid.isNotEmpty()) add(sid)
            }
        }
        val mcpCallsArr = obj.optJSONArray("mcpRefreshCalls") ?: JSONArray()
        val mcpRefreshCalls = buildList {
            for (i in 0 until mcpCallsArr.length()) {
                val item = mcpCallsArr.optJSONObject(i) ?: continue
                val sid = item.optString("serverId", "").trim()
                val tool = item.optString("toolName", "").trim()
                if (sid.isNotEmpty() && tool.isNotEmpty()) {
                    add(
                        McpRefreshCall(
                            serverId = sid,
                            toolName = tool,
                            argumentsJson = item.optString("argumentsJson", "{}").ifBlank { "{}" }
                        )
                    )
                }
            }
        }
        val interaction = WidgetInteraction.entries.firstOrNull {
            it.name == obj.optString("interaction")
        } ?: WidgetInteraction.TALKABLE
        val refresh = WidgetRefresh.entries.firstOrNull {
            it.name == obj.optString("refresh")
        } ?: WidgetRefresh.DAILY
        val err = if (obj.isNull("lastError")) null else obj.optString("lastError", "").ifBlank { null }
        TodayWidgetSpec(
            id = obj.getString("id"),
            templateId = obj.optString("templateId", ""),
            title = obj.optString("title", "Widget"),
            prompt = obj.optString("prompt", ""),
            interaction = interaction,
            refresh = refresh,
            includeDaymark = obj.optBoolean("includeDaymark", false),
            includeNotifications = obj.optBoolean("includeNotifications", false),
            notificationFilter = obj.optString("notificationFilter", "mail"),
            includeGmail = obj.optBoolean("includeGmail", false),
            gmailQuery = obj.optString("gmailQuery", "newer_than:1d").ifBlank { "newer_than:1d" },
            mcpServerIds = mcpServerIds,
            mcpRefreshCalls = mcpRefreshCalls,
            feeds = feeds,
            manualContext = obj.optString("manualContext", ""),
            dataSchema = obj.optString("dataSchema", ""),
            lastUpdatedAt = obj.optLong("lastUpdatedAt", 0L),
            lastUpdatedDay = obj.optLong("lastUpdatedDay", -1L),
            lastError = err,
            pinnedHeightDp = obj.optInt("pinnedHeightDp", 180).coerceIn(64, 960),
            order = obj.optInt("order", 0),
            onToday = obj.optBoolean("onToday", true)
        )
    }.getOrNull()
}

/**
 * Prompt templates, Daymark theme CSS generation, safe HTML shell assembly, and pure response parsers
 * for Daymark's embedded Today AI widgets.
 */
internal object TodayWidgetSkill {

    private fun Color.toCssHex(): String {
        val argb = toArgb()
        return String.format(Locale.US, "#%06X", argb and 0xFFFFFF)
    }

    private fun Color.toCssRgba(alphaOverride: Float? = null): String {
        val argb = toArgb()
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        val a = alphaOverride ?: (((argb ushr 24) and 0xFF) / 255f)
        return String.format(Locale.US, "rgba(%d, %d, %d, %.3f)", r, g, b, a)
    }

    /** Generates CSS custom properties and base reset matching Daymark's Zen (dark) / Sorbet (light) palette. */
    fun themeCss(light: Boolean, accent: Accent): String {
        val vars = if (light) {
            """
            :root {
              color-scheme: light;
              --bg: transparent;
              --surface: rgba(42, 31, 26, 0.04);
              --surface-raised: #F1F1F1;
              --border: rgba(42, 31, 26, 0.10);
              --text: #221A16;
              --muted: #75685F;
              --accent: ${accent.fill.toCssHex()};
              --accent-ink: ${accent.ink.toCssHex()};
              --accent-soft: ${accent.container.toCssHex()};
              --on-accent: ${accent.onFill.toCssHex()};
              --amber: #E07B00;
              --danger: #E5303A;
            }
            """.trimIndent()
        } else {
            """
            :root {
              color-scheme: dark;
              --bg: transparent;
              --surface: rgba(255, 255, 255, 0.07);
              --surface-raised: rgba(255, 255, 255, 0.13);
              --border: rgba(255, 255, 255, 0.12);
              --text: #EDEAE3;
              --muted: #A39F96;
              --accent: #7FA595;
              --accent-ink: #B4CDBF;
              --accent-soft: ${Color(0x4D9DBBAB).toCssRgba()};
              --on-accent: #14201A;
              --amber: #D9BC8C;
              --danger: #DE8E80;
            }
            """.trimIndent()
        }
        return """
            $vars
            *, *::before, *::after { box-sizing: border-box; }
            html, body {
              margin: 0;
              padding: 0;
              background: var(--bg);
              color: var(--text);
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
              font-size: 14px;
              line-height: 1.45;
              overflow-x: hidden;
              -webkit-tap-highlight-color: transparent;
            }
            a { color: var(--accent-ink); text-decoration: none; }
        """.trimIndent()
    }

    /** Polished fallback template used if a model omits or breaks `<template>`. */
    val FALLBACK_TEMPLATE: String = """
        <style>
          .dw-wrap { display: flex; flex-direction: column; gap: 10px; padding: 2px 0; }
          .dw-head { display: flex; flex-direction: column; gap: 4px; }
          .dw-headline { font-size: 15px; font-weight: 600; color: var(--text); }
          .dw-summary { font-size: 13px; color: var(--muted); line-height: 1.45; }
          .dw-stats { display: flex; flex-wrap: wrap; gap: 8px; }
          .dw-stat {
            flex: 1 1 88px;
            background: var(--surface);
            border: 1px solid var(--border);
            border-radius: 12px;
            padding: 8px 10px;
          }
          .dw-stat-val { font-size: 16px; font-weight: 700; color: var(--accent-ink); }
          .dw-stat-lbl { font-size: 11px; color: var(--muted); margin-top: 1px; }
          .dw-section { display: flex; flex-direction: column; gap: 6px; }
          .dw-sec-title {
            font-size: 11px;
            font-weight: 600;
            letter-spacing: 0.08em;
            text-transform: uppercase;
            color: var(--muted);
            padding-top: 2px;
          }
          .dw-item {
            background: var(--surface);
            border: 1px solid var(--border);
            border-radius: 12px;
            padding: 9px 11px;
            display: flex;
            flex-direction: column;
            gap: 4px;
          }
          .dw-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
          .dw-item-title { font-size: 13.5px; font-weight: 600; color: var(--text); }
          .dw-item-meta { font-size: 11.5px; color: var(--muted); }
          .dw-badge {
            font-size: 10.5px;
            font-weight: 600;
            padding: 2px 7px;
            border-radius: 999px;
            background: var(--accent-soft);
            color: var(--accent-ink);
            white-space: nowrap;
          }
          .dw-chips { display: flex; flex-wrap: wrap; gap: 6px; padding-top: 2px; }
          .dw-chip {
            border: 1px solid var(--border);
            background: var(--surface-raised);
            color: var(--text);
            font-size: 12px;
            font-weight: 500;
            border-radius: 999px;
            padding: 5px 11px;
            cursor: pointer;
          }
          .dw-empty { font-size: 13px; color: var(--muted); padding: 6px 0; }
        </style>
        <div id="dw-root" class="dw-wrap"></div>
        <script>
          window.renderWidget = function(data) {
            var root = document.getElementById('dw-root');
            if (!root) return;
            root.innerHTML = '';
            data = data || {};
            function el(tag, cls, text) {
              var node = document.createElement(tag);
              if (cls) node.className = cls;
              if (text !== undefined && text !== null) node.textContent = String(text);
              return node;
            }
            var headline = data.headline || data.title || '';
            var summary = data.summary || data.subtitle || '';
            if (headline || summary) {
              var head = el('div', 'dw-head');
              if (headline) head.appendChild(el('div', 'dw-headline', headline));
              if (summary) head.appendChild(el('div', 'dw-summary', summary));
              root.appendChild(head);
            }
            if (Array.isArray(data.stats) && data.stats.length) {
              var statsRow = el('div', 'dw-stats');
              data.stats.forEach(function(st) {
                var card = el('div', 'dw-stat');
                card.appendChild(el('div', 'dw-stat-val', st.value !== undefined ? st.value : '—'));
                card.appendChild(el('div', 'dw-stat-lbl', st.label || ''));
                statsRow.appendChild(card);
              });
              root.appendChild(statsRow);
            }
            function renderItems(items, container) {
              items.forEach(function(item) {
                if (typeof item === 'string') {
                  container.appendChild(el('div', 'dw-item', item));
                  return;
                }
                var card = el('div', 'dw-item');
                var top = el('div', 'dw-row');
                var titleText = item.title || item.name || item.subject || item.label || '';
                if (item.url) {
                  var a = el('a', 'dw-item-title', titleText || item.url);
                  a.href = item.url;
                  top.appendChild(a);
                } else {
                  top.appendChild(el('div', 'dw-item-title', titleText));
                }
                var badge = item.badge || item.tag || item.priority || item.status || '';
                if (badge) top.appendChild(el('span', 'dw-badge', badge));
                card.appendChild(top);
                var sub = item.summary || item.detail || item.details || item.snippet || '';
                if (sub) card.appendChild(el('div', 'dw-summary', sub));
                var meta = item.meta || item.time || item.sender || item.source || '';
                if (meta) card.appendChild(el('div', 'dw-item-meta', meta));
                if (window.__WIDGET_TALKABLE__ && item.askPrompt) {
                  var chips = el('div', 'dw-chips');
                  var btn = el('button', 'dw-chip', item.askLabel || 'Ask about this');
                  btn.type = 'button';
                  btn.onclick = function() { window.askWidget(item.askPrompt); };
                  chips.appendChild(btn);
                  card.appendChild(chips);
                }
                container.appendChild(card);
              });
            }
            var groups = data.sections || data.groups;
            if (Array.isArray(groups) && groups.length) {
              groups.forEach(function(sec) {
                var box = el('div', 'dw-section');
                if (sec.title || sec.name) box.appendChild(el('div', 'dw-sec-title', sec.title || sec.name));
                if (Array.isArray(sec.items)) renderItems(sec.items, box);
                root.appendChild(box);
              });
            }
            if (Array.isArray(data.items) && data.items.length) {
              var box = el('div', 'dw-section');
              renderItems(data.items, box);
              root.appendChild(box);
            }
            var prompts = data.actions || data.chips || data.prompts;
            if (window.__WIDGET_TALKABLE__ && Array.isArray(prompts) && prompts.length) {
              var bar = el('div', 'dw-chips');
              prompts.forEach(function(p) {
                var label = typeof p === 'string' ? p : (p.label || p.title || p.prompt || '');
                var promptText = typeof p === 'string' ? p : (p.prompt || p.label || '');
                if (!label) return;
                var btn = el('button', 'dw-chip', label);
                btn.type = 'button';
                btn.onclick = function() { window.askWidget(promptText); };
                bar.appendChild(btn);
              });
              root.appendChild(bar);
            }
            if (!root.childElementCount) {
              root.appendChild(el('div', 'dw-empty', 'Nothing to show yet.'));
            }
            if (window.__reportHeight) window.__reportHeight();
          };
        </script>
    """.trimIndent()

    /**
     * Wraps [templateHtml] and [dataJson] into a self-contained HTML5 document with Daymark CSS variables,
     * dynamic height reporting, live theme switching, and talkable bridge wiring.
     */
    fun buildPreviewHtml(
        templateHtml: String,
        dataJson: String,
        themeCss: String,
        talkable: Boolean
    ): String {
        val validJson = extractJsonObject(dataJson) ?: "{}"
        // Escape sequences that could close <script> early or break JS string/line literals.
        val safeData = validJson
            .replace("</", "<\\/")
            .replace("<!--", "<\\!--")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        val bodySnippet = unwrapTemplateSnippet(templateHtml)

        return """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
              <style id="daymark-theme">$themeCss</style>
              <script>
                window.__WIDGET_TALKABLE__ = $talkable;
                window.__WIDGET_DATA__ = $safeData;
                window.askWidget = function(prompt) {
                  if (!window.__WIDGET_TALKABLE__) return;
                  if (window.DaymarkWidget && typeof window.DaymarkWidget.onAsk === 'function') {
                    window.DaymarkWidget.onAsk(String(prompt || ''));
                  }
                };
                window.__reportHeight = function() {
                  if (window.__heightRaf) cancelAnimationFrame(window.__heightRaf);
                  window.__heightRaf = requestAnimationFrame(function() {
                    var stage = document.getElementById('dw-stage');
                    var h = stage ? Math.ceil(stage.getBoundingClientRect().height) : 0;
                    if (!h && document.body) {
                      h = Math.ceil(document.body.getBoundingClientRect().height);
                    }
                    if (h > 0 && window.DaymarkWidget && typeof window.DaymarkWidget.onHeight === 'function') {
                      window.DaymarkWidget.onHeight(h);
                    }
                  });
                };
                window.applyDaymarkTheme = function(cssText) {
                  var el = document.getElementById('daymark-theme');
                  if (el) el.textContent = cssText;
                  if (window.__reportHeight) window.__reportHeight();
                };
              </script>
            </head>
            <body>
              <div id="dw-stage" style="display:flow-root;">$bodySnippet</div>
              <script>
                (function() {
                  function boot() {
                    try {
                      if (typeof window.renderWidget === 'function') {
                        window.renderWidget(window.__WIDGET_DATA__);
                      } else {
                        var st = document.getElementById('dw-stage') || document.body;
                        st.innerHTML = '<div style="color:var(--muted);font-size:13px;">Widget renderer missing. Tap refresh to update.</div>';
                      }
                    } catch (err) {
                      var msg = (err && err.message) ? err.message : 'Could not render widget.';
                      var box = document.createElement('div');
                      box.style.cssText = 'color:var(--danger);font-size:12px;padding:6px 0;';
                      box.textContent = 'Render error: ' + msg;
                      (document.getElementById('dw-stage') || document.body).appendChild(box);
                    }
                    var stage = document.getElementById('dw-stage');
                    if (window.ResizeObserver && stage) {
                      new ResizeObserver(function() { window.__reportHeight(); }).observe(stage);
                    }
                    if (window.MutationObserver && stage) {
                      new MutationObserver(function() { window.__reportHeight(); }).observe(stage, {
                        childList: true, subtree: true, attributes: true, characterData: true
                      });
                    }
                    document.addEventListener('toggle', function() { window.__reportHeight(); }, true);
                    window.__reportHeight();
                  }
                  if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', boot);
                  } else {
                    boot();
                  }
                  window.addEventListener('load', function() { window.__reportHeight(); });
                })();
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun unwrapTemplateSnippet(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.contains("<body", ignoreCase = true)) return trimmed
        val styleBlocks = Regex("(?is)<style\\b[^>]*>.*?</style>").findAll(trimmed).map { it.value }.joinToString("\n")
        val bodyInner = Regex("(?is)<body\\b[^>]*>(.*?)</body>").find(trimmed)?.groupValues?.get(1) ?: trimmed
        return listOf(styleBlocks, bodyInner).filter { it.isNotBlank() }.joinToString("\n")
    }

    /** Fast data-only refresh prompt populating a built-in widget's JSON schema. */
    fun dataUpdateSystemPrompt(spec: TodayWidgetSpec): String {
        val builtIn = BuiltInWidgets.byId(spec.templateId)
        val schema = builtIn?.dataSchema ?: spec.dataSchema.ifBlank {
            "A JSON object with headline, summary, optional stats array [{label, value}], and sections/items arrays matching the widget goal."
        }
        val goal = spec.prompt.ifBlank { builtIn?.defaultSpec?.prompt.orEmpty() }
        return """
            You refresh the JSON data for a built-in Daymark Today widget titled "${spec.title}".
            Widget focus: $goal

            Expected JSON schema:
            $schema

            Rules:
            - Strictly ground every field in the provided source context. NEVER invent emails, notifications, tasks, events, numbers, or links.
            - If a source has no items or is empty, reflect that honestly in the JSON (empty arrays and a calm summary).
            - Reply with ONLY a valid JSON object matching the schema (no markdown explanation, no HTML).
        """.trimIndent()
    }

    /** System prompt for conversational follow-ups on a talkable widget. */
    fun chatSystemPrompt(
        spec: TodayWidgetSpec,
        currentDataJson: String,
        sourceContext: String
    ): String = """
        You are the assistant for Daymark's Today widget "${spec.title}".
        Widget goal: ${spec.prompt}

        Current widget data (JSON):
        ${currentDataJson.ifBlank { "{}" }}

        Widget data schema:
        ${spec.dataSchema.ifBlank { "JSON object matching the current widget data structure." }}

        Latest source context:
        ${sourceContext.ifBlank { "(No external source context configured.)" }}

        Rules:
        - Answer calmly, concisely, and directly in plain text or short `- ` bullets. Never invent facts beyond the current widget data and source context.
        - If the user asks to update, filter, reorganize, add to, or edit what the widget shows (or pastes new information to incorporate), ALSO append an updated complete JSON object at the very end of your reply inside:
          <widget_data>{...}</widget_data>
        - Only include `<widget_data>` when the widget's displayed data should change, and ensure the JSON matches the widget's schema cleanly.
    """.trimIndent()

    /**
     * Extracts the trimmed inner content of `<tag>...</tag>` (case-insensitive), falling back to an
     * unclosed `<tag ...>...` up to the next `<schema`, `<template`, `<data`, or end-of-string.
     */
    internal fun extractTag(text: String, tag: String): String? {
        val escaped = Regex.escape(tag)
        val closed = Regex("(?is)<$escaped\\b[^>]*>(.*?)</$escaped>")
        closed.find(text)?.groupValues?.get(1)?.trim()?.let { return it }
        val unclosed = Regex("(?is)<$escaped\\b[^>]*>(.*?)(?=<(?:schema|template|data)\\b|\\z)")
        return unclosed.find(text)?.groupValues?.get(1)?.trim()
    }

    /**
     * Extracts and validates a JSON object from [text], handling surrounding prose, markdown code fences,
     * and minor LLM JSON syntax slips (`//` line comments and trailing commas).
     * Uses pure-Kotlin JSON validation so both Android runtime and JVM unit tests validate syntax accurately.
     */
    internal fun extractJsonObject(text: String): String? {
        val stripped = stripLineCommentsOutsideStrings(stripCodeFences(text)).trim()
        if (stripped.startsWith("{") && stripped.endsWith("}")) {
            validateJsonObject(stripped)?.let { return it }
        }
        var searchFrom = 0
        while (searchFrom < stripped.length) {
            val start = stripped.indexOf('{', searchFrom)
            if (start < 0) return null
            val end = findBalancedBraceEnd(stripped, start)
            if (end > start) {
                val candidate = stripped.substring(start, end + 1)
                validateJsonObject(candidate)?.let { return it }
            }
            searchFrom = start + 1
        }
        return null
    }

    private fun validateJsonObject(candidate: String): String? {
        val withoutComments = stripLineCommentsOutsideStrings(candidate).trim()
        val sanitized = if (JsonValidator.isValidObject(withoutComments)) {
            withoutComments
        } else {
            withoutComments.replace(Regex(",\\s*([}\\]])"), "$1").trim()
        }
        if (!JsonValidator.isValidObject(sanitized)) return null
        val androidSerialized = runCatching { JSONObject(sanitized).toString() }.getOrNull()
        return androidSerialized?.takeIf { it.isNotBlank() } ?: sanitized
    }

    private fun stripLineCommentsOutsideStrings(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        var inString = false
        var escaped = false
        while (i < raw.length) {
            val ch = raw[i]
            if (inString) {
                out.append(ch)
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                i++
            } else {
                if (ch == '"') {
                    inString = true
                    out.append(ch)
                    i++
                } else if (ch == '/' && i + 1 < raw.length && raw[i + 1] == '/') {
                    i += 2
                    while (i < raw.length && raw[i] != '\n' && raw[i] != '\r') {
                        i++
                    }
                } else {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }

    private object JsonValidator {
        fun isValidObject(src: String): Boolean {
            val p = Parser(src)
            p.skipWs()
            if (!p.parseObject()) return false
            p.skipWs()
            return p.pos == src.length
        }

        private class Parser(private val s: String) {
            var pos = 0

            fun skipWs() {
                while (pos < s.length && s[pos].isWhitespace()) pos++
            }

            fun parseValue(): Boolean {
                skipWs()
                if (pos >= s.length) return false
                return when (s[pos]) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    't' -> matchLiteral("true")
                    'f' -> matchLiteral("false")
                    'n' -> matchLiteral("null")
                    '-', in '0'..'9' -> parseNumber()
                    else -> false
                }
            }

            fun parseObject(): Boolean {
                if (pos >= s.length || s[pos] != '{') return false
                pos++
                skipWs()
                if (pos < s.length && s[pos] == '}') { pos++; return true }
                while (true) {
                    skipWs()
                    if (!parseString()) return false
                    skipWs()
                    if (pos >= s.length || s[pos] != ':') return false
                    pos++
                    if (!parseValue()) return false
                    skipWs()
                    if (pos >= s.length) return false
                    when (s[pos]) {
                        ',' -> pos++
                        '}' -> { pos++; return true }
                        else -> return false
                    }
                }
            }

            private fun parseArray(): Boolean {
                if (pos >= s.length || s[pos] != '[') return false
                pos++
                skipWs()
                if (pos < s.length && s[pos] == ']') { pos++; return true }
                while (true) {
                    if (!parseValue()) return false
                    skipWs()
                    if (pos >= s.length) return false
                    when (s[pos]) {
                        ',' -> pos++
                        ']' -> { pos++; return true }
                        else -> return false
                    }
                }
            }

            private fun parseString(): Boolean {
                if (pos >= s.length || s[pos] != '"') return false
                pos++
                while (pos < s.length) {
                    val ch = s[pos++]
                    if (ch == '"') return true
                    if (ch == '\\') {
                        if (pos >= s.length) return false
                        val esc = s[pos++]
                        if (esc == 'u') {
                            if (pos + 4 > s.length) return false
                            for (i in 0 until 4) {
                                val h = s[pos++]
                                val hex = h in '0'..'9' || h in 'a'..'f' || h in 'A'..'F'
                                if (!hex) return false
                            }
                        } else if (esc !in "\"\\/bfnrt") return false
                    } else if (ch.code < 0x20) return false
                }
                return false
            }

            private fun parseNumber(): Boolean {
                val start = pos
                if (pos < s.length && s[pos] == '-') pos++
                if (pos >= s.length || s[pos] !in '0'..'9') return false
                if (s[pos] == '0') pos++ else while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos < s.length && s[pos] == '.') {
                    pos++
                    if (pos >= s.length || s[pos] !in '0'..'9') return false
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                    pos++
                    if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                    if (pos >= s.length || s[pos] !in '0'..'9') return false
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                return pos > start
            }

            private fun matchLiteral(lit: String): Boolean {
                if (!s.startsWith(lit, pos)) return false
                pos += lit.length
                return true
            }
        }
    }

    private fun findBalancedBraceEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun stripCodeFences(raw: String): String {
        val trimmed = raw.trim()
        val fenced = Regex("(?is)^```[a-zA-Z0-9_-]*\\s*\\n?(.*?)\\n?```$").find(trimmed)
        return (fenced?.groupValues?.get(1) ?: trimmed).trim()
    }

    /**
     * Splits a talkable widget chat reply into `(cleanVisibleReply, updatedDataJsonOrNull)` by extracting
     * and stripping any trailing or inline `<widget_data>{...}</widget_data>` block.
     */
    internal fun extractChatDataUpdate(reply: String): Pair<String, String?> {
        val tagPattern = Regex("(?is)<widget_data\\b[^>]*>(.*?)</widget_data>")
        val match = tagPattern.find(reply) ?: return reply.trim() to null
        val json = extractJsonObject(match.groupValues[1])
        val visible = tagPattern.replace(reply, "").trim()
        return visible to json
    }
}

/**
 * Executes AI data refreshes for built-in Today widgets and persists results via [TodayWidgetStore].
 */
internal object TodayWidgetRunner {

    /** Refreshes a widget's JSON data against [sourceText] using its built-in template and schema. */
    suspend fun refreshWidgetData(
        context: Context,
        spec: TodayWidgetSpec,
        sourceText: String,
        light: Boolean,
        accent: Accent,
        onStatus: (AiStatus) -> Unit = {}
    ): TodayWidgetSpec {
        val builtIn = BuiltInWidgets.byId(spec.templateId)
        val effectiveSpec = if (builtIn != null && spec.dataSchema != builtIn.dataSchema) {
            spec.copy(dataSchema = builtIn.dataSchema)
        } else {
            spec
        }
        val userTurn = buildString {
            appendLine("Refresh the widget data for \"${effectiveSpec.title}\".")
            appendLine("Source context:")
            appendLine(sourceText.ifBlank { "(No external source context provided.)" })
        }
        return try {
            val reply = Ai.stream(
                context = context,
                system = TodayWidgetSkill.dataUpdateSystemPrompt(effectiveSpec),
                turns = listOf(AiTurn(true, userTurn)),
                maxTokens = 2000,
                effort = AiEffort.LOW,
                onStatus = onStatus
            )
            val dataJson = TodayWidgetSkill.extractJsonObject(reply)
                ?: throw AiException("Couldn't parse updated widget data.")
            val updated = effectiveSpec.copy(
                lastUpdatedAt = System.currentTimeMillis(),
                lastUpdatedDay = LocalDate.now().toEpochDay(),
                lastError = null
            )
            TodayWidgetStore.upsert(context, updated)
            if (builtIn != null) {
                TodayWidgetStore.saveTemplate(context, updated.id, builtIn.templateHtml, builtIn.dataSchema)
            }
            TodayWidgetStore.saveDataAndPreview(context, updated.id, dataJson, light, accent)
            updated
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val failed = effectiveSpec.copy(lastError = t.message ?: "Couldn't refresh widget.")
            TodayWidgetStore.upsert(context, failed)
            failed
        }
    }
}
