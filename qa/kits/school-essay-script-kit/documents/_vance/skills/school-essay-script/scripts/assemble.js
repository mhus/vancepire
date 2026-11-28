/**
 * school-essay-script-kit / scripts/assemble.js — deterministic
 * persistence of a {topic, sources, chapters} payload.
 *
 * @description Persists Pro/Contra essay payload to 8 essay/* docs
 * @version     1.0.0
 * @timeout     30s
 * @requiresTools doc_write
 */
// Mounted as the virtual tool
// `skill_school-essay-script__assemble`. Takes a payload of the
// form:
//   { topic: "...", sources: [...], chapters: {einleitung, pro,
//     contra, vergleich, fazit} }
// and deterministically writes the 5+3 = 8 essay/* files via
// doc_write (upsert: create-or-overwrite by path). No LLM call inside.
//
// Returns:
//   { ok: true, marker, filesWritten: [...], totalChars }
//
// The `marker` is the assertion contract for the E2E test — its
// presence in the worker's reply is proof that the script ran.

(function () {
    var CHAPTER_ORDER = ['einleitung', 'pro', 'contra', 'vergleich', 'fazit'];
    var MARKER = 'SCHOOL-ESSAY-SCRIPT-XJ4K9-ASSEMBLED';

    if (!args || typeof args !== 'object') {
        throw new Error('assemble: args object is required');
    }
    var topic = String(args.topic || '').trim();
    if (!topic) {
        throw new Error('assemble: args.topic is required');
    }
    var sources = Array.isArray(args.sources) ? args.sources : [];
    var chapters = (args.chapters && typeof args.chapters === 'object')
            ? args.chapters : {};

    // Sanity: every chapter must be present and non-trivial.
    for (var i = 0; i < CHAPTER_ORDER.length; i++) {
        var key = CHAPTER_ORDER[i];
        var body = chapters[key];
        if (typeof body !== 'string' || body.trim().length < 50) {
            throw new Error('assemble: chapters.' + key
                    + ' must be a non-empty markdown string (got '
                    + (body == null ? 'null' : typeof body + ' '
                            + (body && body.length) + ' chars') + ')');
        }
    }

    function write(path, content) {
        vance.tools.call('doc_write', {
            path: path,
            kind: 'text',
            content: content
        });
        return content.length;
    }

    var filesWritten = [];
    var totalChars = 0;

    // 1. research-question.md
    var rqContent = '# Forschungsfrage\n\n' + topic + '\n';
    totalChars += write('essay/research-question.md', rqContent);
    filesWritten.push('essay/research-question.md');

    // 2. sources.md
    var sourcesLines = ['# Quellen\n'];
    for (var s = 0; s < sources.length; s++) {
        var src = sources[s] || {};
        var title = String(src.title || src.url || '(untitled)').trim();
        var url = String(src.url || '').trim();
        if (url) {
            sourcesLines.push('- [' + title + '](' + url + ')');
        } else {
            sourcesLines.push('- ' + title);
        }
    }
    var sourcesContent = sourcesLines.join('\n') + '\n';
    totalChars += write('essay/sources.md', sourcesContent);
    filesWritten.push('essay/sources.md');

    // 3-7. chapters/<NN>-<slug>.md
    for (var c = 0; c < CHAPTER_ORDER.length; c++) {
        var slug = CHAPTER_ORDER[c];
        var nn = (c < 9 ? '0' : '') + (c + 1);
        var chapterPath = 'essay/chapters/' + nn + '-' + slug + '.md';
        totalChars += write(chapterPath, chapters[slug].trim() + '\n');
        filesWritten.push(chapterPath);
    }

    // 8. final-essay.md — concat all chapters with --- separators.
    var finalParts = ['# ' + topic + '\n'];
    for (var f = 0; f < CHAPTER_ORDER.length; f++) {
        finalParts.push(chapters[CHAPTER_ORDER[f]].trim());
    }
    var finalContent = finalParts.join('\n\n---\n\n') + '\n';
    totalChars += write('essay/final-essay.md', finalContent);
    filesWritten.push('essay/final-essay.md');

    vance.log.info('school-essay-script assemble done', {
        topic: topic,
        chapters: CHAPTER_ORDER.length,
        files: filesWritten.length,
        chars: totalChars
    });

    return {
        ok: true,
        marker: MARKER,
        filesWritten: filesWritten,
        totalChars: totalChars
    };
})();
