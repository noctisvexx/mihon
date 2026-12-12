// Bridge between a Venera comic source instance (__source) and Mihon.
//
// Every function returns a JSON string so the Kotlin side only has to parse
// one shape, regardless of how a source structures its return values
// (Comic instances vs plain objects, Map vs object chapters, nested chapter
// groups, the three explore page types, and so on).
(function () {
    'use strict';

    const source = globalThis.__source;
    const imageConfigs = new Map();
    let exploreNextToken = null;
    let searchNextToken = null;

    function comicToJson(comic) {
        if (!comic) return null;
        return {
            id: String(comic.id),
            title: comic.title || '',
            subtitle: comic.subtitle || comic.subTitle || null,
            cover: comic.cover || null,
            tags: Array.isArray(comic.tags) ? comic.tags.map(String) : [],
            description: comic.description || null,
            language: comic.language || null,
            stars: typeof comic.stars === 'number' ? comic.stars : null,
        };
    }

    function comicsToJson(comics) {
        return (comics || []).map(comicToJson).filter((c) => c && c.id && c.title);
    }

    function flattenExploreResult(result) {
        // {comics, maxPage}
        if (result && Array.isArray(result.comics)) {
            return { comics: comicsToJson(result.comics), maxPage: result.maxPage ?? null };
        }
        // [{title, comics, viewMore}] or mixed data
        const parts = Array.isArray(result) ? result : (result && result.data) || null;
        if (Array.isArray(parts)) {
            let comics = [];
            for (const part of parts) {
                if (Array.isArray(part)) comics = comics.concat(comicsToJson(part));
                else if (part && Array.isArray(part.comics)) comics = comics.concat(comicsToJson(part.comics));
                else if (part && part.id) comics.push(comicToJson(part));
            }
            return { comics: comics.filter(Boolean), maxPage: result.maxPage ?? null };
        }
        // {sectionName: Comic[]}
        if (result && typeof result === 'object') {
            let comics = [];
            for (const key of Object.keys(result)) {
                if (Array.isArray(result[key])) comics = comics.concat(comicsToJson(result[key]));
            }
            return { comics: comics, maxPage: null };
        }
        return { comics: [], maxPage: null };
    }

    function defaultOptions(optionList) {
        if (!Array.isArray(optionList)) return [];
        return optionList.map((item) => {
            const options = (item.options || []).map((o) => String(o).split('-')[0]);
            if (item.type === 'multi-select') {
                const def = item.default;
                return JSON.stringify(def == null ? [] : (Array.isArray(def) ? def : [def]));
            }
            if (item.type === 'dropdown') {
                return item.default ?? null;
            }
            return item.default ?? options[0] ?? null;
        });
    }

    function flattenChapters(chapters) {
        const out = [];
        function walk(value, group) {
            if (!value) return;
            const entries = value instanceof Map
                ? Array.from(value.entries())
                : (typeof value === 'object' ? Object.entries(value) : []);
            for (const [key, val] of entries) {
                if (val instanceof Map || (val && typeof val === 'object' && !Array.isArray(val))) {
                    walk(val, String(key));
                } else {
                    out.push({ id: String(key), title: String(val), group: group || null });
                }
            }
        }
        walk(chapters, null);
        return out;
    }

    function tagsToList(tags) {
        if (!tags) return [];
        if (Array.isArray(tags)) return tags.map(String);
        const out = [];
        const entries = tags instanceof Map ? Array.from(tags.entries()) : Object.entries(tags);
        for (const [key, val] of entries) {
            if (Array.isArray(val)) {
                for (const v of val) out.push(String(v));
            } else if (val != null) {
                out.push(String(val));
            }
        }
        return out;
    }

    async function imageConfigJson(url, comicId, epId) {
        let config = null;
        if (source.comic && typeof source.comic.onImageLoad === 'function') {
            try {
                config = await source.comic.onImageLoad(url, comicId, epId);
            } catch (e) {
                config = null;
            }
        }
        if (!config) return { url: url, method: null, headers: {}, data: null };
        imageConfigs.set(url, config);
        return {
            url: config.url || url,
            method: config.method || null,
            headers: config.headers || {},
            data: typeof config.data === 'string' ? config.data : null,
            hasOnResponse: typeof config.onResponse === 'function',
            hasModifyImage: !!config.modifyImage,
            hasOnLoadFailed: typeof config.onLoadFailed === 'function',
        };
    }

    globalThis.__mihon = {
        meta: function () {
            const settings = {};
            if (source.settings) {
                for (const key of Object.keys(source.settings)) {
                    const s = source.settings[key] || {};
                    settings[key] = {
                        title: s.title || key,
                        type: s.type || 'input',
                        default: s.default ?? null,
                        options: (s.options || []).map((o) =>
                            typeof o === 'object'
                                ? { value: String(o.value ?? ''), text: String(o.text ?? o.value ?? '') }
                                : { value: String(o), text: String(o) }),
                    };
                }
            }
            return JSON.stringify({
                name: source.name || '',
                key: source.key || '',
                version: source.version || '',
                url: source.url || '',
                settings: settings,
                hasAccount: !!source.account,
                hasPasswordLogin: !!(source.account && source.account.login),
                hasWebviewLogin: !!(source.account && source.account.loginWithWebview),
                hasCookieLogin: !!(source.account && source.account.loginWithCookies),
                registerWebsite: (source.account && source.account.registerWebsite) || null,
                exploreTitles: (source.explore || []).map((e) => e.title || ''),
                isLogged: !!source.isLogged,
            });
        },

        explore: async function (page) {
            const pages = source.explore || [];
            if (pages.length === 0) return JSON.stringify({ comics: [], hasNextPage: false });
            const explorePage = pages[0];
            let result;
            if (typeof explorePage.load === 'function') {
                result = await explorePage.load(
                    explorePage.type === 'singlePageWithMultiPart' ? null : page);
            } else if (typeof explorePage.loadNext === 'function') {
                if (page === 1) exploreNextToken = null;
                result = await explorePage.loadNext(exploreNextToken);
                exploreNextToken = result ? result.next : null;
                const comics = comicsToJson(result ? result.comics : []);
                return JSON.stringify({
                    comics: comics,
                    hasNextPage: exploreNextToken !== null && exploreNextToken !== undefined,
                });
            } else {
                return JSON.stringify({ comics: [], hasNextPage: false });
            }
            const flat = flattenExploreResult(result);
            const hasNextPage = flat.maxPage != null
                ? page < flat.maxPage
                : (explorePage.type === 'multiPageComicList' && flat.comics.length > 0);
            // Single-page explore results repeat on later pages; report no next page.
            return JSON.stringify({
                comics: page > 1 && flat.maxPage == null &&
                    explorePage.type !== 'multiPageComicList' ? [] : flat.comics,
                hasNextPage: hasNextPage,
            });
        },

        search: async function (keyword, page) {
            const search = source.search || {};
            const options = defaultOptions(search.optionList);
            if (typeof search.load === 'function') {
                const result = await search.load(keyword, options, page);
                const comics = comicsToJson(result ? result.comics : []);
                const maxPage = result ? result.maxPage : null;
                return JSON.stringify({
                    comics: comics,
                    hasNextPage: maxPage != null ? page < maxPage : comics.length > 0,
                });
            }
            if (typeof search.loadNext === 'function') {
                if (page === 1) searchNextToken = null;
                const result = await search.loadNext(keyword, options, searchNextToken);
                searchNextToken = result ? result.next : null;
                return JSON.stringify({
                    comics: comicsToJson(result ? result.comics : []),
                    hasNextPage: searchNextToken !== null && searchNextToken !== undefined,
                });
            }
            return JSON.stringify({ comics: [], hasNextPage: false });
        },

        loadInfo: async function (comicId) {
            const details = await source.comic.loadInfo(comicId);
            return JSON.stringify({
                title: details.title || '',
                subtitle: details.subtitle || details.subTitle || null,
                cover: details.cover || null,
                description: details.description || null,
                tags: tagsToList(details.tags),
                chapters: flattenChapters(details.chapters),
                recommend: comicsToJson(details.recommend),
                uploader: details.uploader || null,
                updateTime: details.updateTime || null,
                url: details.url || null,
                stars: typeof details.stars === 'number' ? details.stars : null,
                isFavorite: details.isFavorite ?? null,
            });
        },

        loadEp: async function (comicId, epId) {
            const result = await source.comic.loadEp(comicId, epId);
            const images = Array.isArray(result) ? result : (result && result.images) || [];
            const pages = [];
            for (const image of images) {
                pages.push(await imageConfigJson(String(image), comicId, epId));
            }
            return JSON.stringify({ pages: pages });
        },

        retryImage: async function (url, comicId, epId) {
            const config = imageConfigs.get(url);
            if (!config || typeof config.onLoadFailed !== 'function') return null;
            const next = await config.onLoadFailed();
            if (!next) return null;
            imageConfigs.set(url, next);
            return JSON.stringify({
                url: next.url || url,
                method: next.method || null,
                headers: next.headers || {},
                data: typeof next.data === 'string' ? next.data : null,
                hasOnResponse: typeof next.onResponse === 'function',
                hasModifyImage: !!next.modifyImage,
                hasOnLoadFailed: typeof next.onLoadFailed === 'function',
            });
        },

        login: async function (account, password) {
            if (!source.account || typeof source.account.login !== 'function') {
                throw 'This source does not support password login';
            }
            const result = await source.account.login(account, password);
            source.saveData('account', [account, password]);
            return JSON.stringify({ ok: true, result: result == null ? null : String(result) });
        },

        logout: async function () {
            if (source.account && typeof source.account.logout === 'function') {
                await source.account.logout();
            }
            source.deleteData('account');
            return JSON.stringify({ ok: true });
        },
    };
})();
