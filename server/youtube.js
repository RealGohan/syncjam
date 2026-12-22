const VIDEO_ID_REGEX = /^[a-zA-Z0-9_-]{11}$/;

/**
 * Extract an 11-character YouTube video ID from a raw ID or YouTube / YouTube Music URL.
 * @param {string} input
 * @returns {string | null}
 */
export function extractYouTubeVideoId(input) {
  if (typeof input !== 'string') return null;
  const trimmed = input.trim();
  if (!trimmed) return null;

  if (VIDEO_ID_REGEX.test(trimmed)) {
    return trimmed;
  }

  let parsed;
  try {
    parsed = new URL(trimmed.startsWith('http') ? trimmed : `https://${trimmed}`);
  } catch {
    return null;
  }

  const host = parsed.hostname.toLowerCase().replace(/^www\./, '');
  let candidate = null;

  if (host === 'youtu.be') {
    candidate = parsed.pathname.split('/').filter(Boolean)[0] ?? null;
  } else if (
    host === 'youtube.com' ||
    host === 'm.youtube.com' ||
    host === 'music.youtube.com' ||
    host === 'youtube-nocookie.com'
  ) {
    const vParam = parsed.searchParams.get('v');
    if (vParam) {
      candidate = vParam;
    } else {
      const parts = parsed.pathname.split('/').filter(Boolean);
      if (parts.length >= 2 && ['embed', 'shorts', 'live', 'v'].includes(parts[0])) {
        candidate = parts[1];
      }
    }
  }

  return candidate && VIDEO_ID_REGEX.test(candidate) ? candidate : null;
}

/**
 * Resolve metadata for a YouTube or YouTube Music video using the public oEmbed endpoint.
 * Falls back cleanly to a minimal metadata object if oEmbed cannot be reached.
 * @param {string} input
 * @param {typeof fetch} [fetchImpl]
 */
export async function resolveYouTubeVideo(input, fetchImpl = fetch) {
  const videoId = extractYouTubeVideoId(input);
  if (!videoId) {
    const err = new Error('Please paste a valid YouTube or YouTube Music video link or ID.');
    err.statusCode = 400;
    throw err;
  }

  const watchUrl = `https://www.youtube.com/watch?v=${videoId}`;
  const fallback = {
    videoId,
    title: `YouTube Video (${videoId})`,
    author: 'YouTube',
    thumbnail: `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`,
    url: watchUrl,
  };

  try {
    const oembedUrl = `https://www.youtube.com/oembed?url=${encodeURIComponent(watchUrl)}&format=json`;
    const response = await fetchImpl(oembedUrl, {
      signal: AbortSignal.timeout(5000),
      headers: { Accept: 'application/json' },
    });
    if (!response.ok) {
      return fallback;
    }
    const data = await response.json();
    return {
      videoId,
      title: typeof data?.title === 'string' && data.title.trim() ? data.title.trim() : fallback.title,
      author: typeof data?.author_name === 'string' && data.author_name.trim() ? data.author_name.trim() : fallback.author,
      thumbnail: `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`,
      url: watchUrl,
    };
  } catch {
    return fallback;
  }
}

/**
 * Search YouTube via YouTube Data API v3 when YOUTUBE_API_KEY is configured.
 * @param {string} query
 * @param {string} [apiKey]
 * @param {typeof fetch} [fetchImpl]
 */
export async function searchYouTube(query, apiKey = process.env.YOUTUBE_API_KEY || '', fetchImpl = fetch) {
  const cleaned = typeof query === 'string' ? query.trim() : '';
  if (!cleaned) {
    return { enabled: Boolean(apiKey), results: [] };
  }

  if (!apiKey) {
    return {
      enabled: false,
      results: [],
      message: 'Keyword search requires an optional free YOUTUBE_API_KEY, or paste any YouTube link directly.',
    };
  }

  const endpoint = new URL('https://www.googleapis.com/youtube/v3/search');
  endpoint.searchParams.set('part', 'snippet');
  endpoint.searchParams.set('type', 'video');
  endpoint.searchParams.set('videoEmbeddable', 'true');
  endpoint.searchParams.set('maxResults', '12');
  endpoint.searchParams.set('q', cleaned);
  endpoint.searchParams.set('key', apiKey);

  const response = await fetchImpl(endpoint, { signal: AbortSignal.timeout(7000) });
  if (!response.ok) {
    const err = new Error(`YouTube search API returned HTTP ${response.status}`);
    err.statusCode = 502;
    throw err;
  }

  const data = await response.json();
  const items = Array.isArray(data?.items) ? data.items : [];
  const results = items
    .map((item) => {
      const videoId = item?.id?.videoId;
      if (!videoId || !VIDEO_ID_REGEX.test(videoId)) return null;
      const snippet = item?.snippet ?? {};
      const thumb =
        snippet?.thumbnails?.medium?.url ||
        snippet?.thumbnails?.high?.url ||
        `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`;
      return {
        videoId,
        title: snippet.title || `YouTube Video (${videoId})`,
        author: snippet.channelTitle || 'YouTube',
        thumbnail: thumb,
        url: `https://www.youtube.com/watch?v=${videoId}`,
      };
    })
    .filter(Boolean);

  return { enabled: true, results };
}
