import express from 'express';
import { SpeechClient } from '@google-cloud/speech';
import textToSpeech, { protos as ttsProtos } from '@google-cloud/text-to-speech';
import { v3 as translateV3 } from '@google-cloud/translate';
import { VertexAI } from '@google-cloud/vertexai';
import admin from 'firebase-admin';
import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';

type TargetLang = 'en' | 'zh' | 'ar-EG' | 'hi' | 'fr' | 'es';
type VoiceGender = 'male' | 'female' | 'auto';

type TranslateSpeakRequest = {
  audioUrl: string;
  targetLang: TargetLang;
  voiceGender: VoiceGender;
};

type TranslateSpeakResponse = {
  transcript: string;
  detectedLang?: string;
  translation: string;
  ttsAudioBase64: string;
  ttsMime: 'audio/mpeg';
};

const PORT = Number(process.env.PORT || '8080');

const GCP_PROJECT = process.env.GCP_PROJECT || process.env.GOOGLE_CLOUD_PROJECT;
const GCP_REGION = process.env.GCP_REGION;
const VERTEX_LOCATION = process.env.VERTEX_LOCATION || process.env.GCP_REGION || 'us-central1';
const GEMINI_MODEL = process.env.GEMINI_MODEL || 'gemini-1.5-pro';
const ALLOW_INSECURE_DEV_AUTH = (process.env.ALLOW_INSECURE_DEV_AUTH || '').toLowerCase() === 'true';
const FIREBASE_PROJECT_ID = process.env.FIREBASE_PROJECT_ID;

if (!GCP_PROJECT) {
  // Not fatal for local dev if ADC supplies project, but Vertex client prefers explicit.
  console.warn('[boot] GCP_PROJECT/GOOGLE_CLOUD_PROJECT not set; some APIs may fail.');
}

function jsonError(res: express.Response, status: number, message: string, details?: unknown) {
  res.status(status).json({ error: message, details });
}

function assertEnvBasics() {
  if (!VERTEX_LOCATION) throw new Error('VERTEX_LOCATION is required');
}

function getBearerToken(req: express.Request): string | null {
  const h = req.header('authorization') || req.header('Authorization');
  if (!h) return null;
  const m = /^Bearer\s+(.+)$/.exec(h);
  return m?.[1] || null;
}

async function verifyFirebaseAuth(req: express.Request): Promise<{ uid: string } | null> {
  const token = getBearerToken(req);
  if (!token) return null;
  const decoded = await admin.auth().verifyIdToken(token);
  return { uid: decoded.uid };
}

async function fetchBytes(url: string): Promise<{ bytes: Buffer; contentType?: string }> {
  const resp = await fetch(url, {
    redirect: 'follow',
    headers: {
      // Some signed URLs require user-agent.
      'User-Agent': 'voice-translate/0.1'
    }
  });
  if (!resp.ok) {
    throw new Error(`Failed to download audio: HTTP ${resp.status}`);
  }
  const contentType = resp.headers.get('content-type') || undefined;
  const ab = await resp.arrayBuffer();
  return { bytes: Buffer.from(ab), contentType };
}

async function runFfmpegToPcmS16le(inputBytes: Buffer): Promise<{ pcm: Buffer; sampleRateHz: number }> {
  // Convert AAC/M4A/etc -> raw signed 16-bit little-endian mono PCM @ 16k.
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'voice-translate-'));
  const inPath = path.join(tmpDir, 'in');
  const outPath = path.join(tmpDir, 'out.pcm');

  await fs.writeFile(inPath, inputBytes);

  const sampleRateHz = 16000;

  await new Promise<void>((resolve, reject) => {
    const p = spawn('ffmpeg', [
      '-hide_banner',
      '-loglevel', 'error',
      '-y',
      '-i', inPath,
      '-ac', '1',
      '-ar', String(sampleRateHz),
      '-f', 's16le',
      outPath
    ]);

    let stderr = '';
    p.stderr.on('data', (d) => (stderr += d.toString('utf8')));

    p.on('error', reject);
    p.on('close', (code) => {
      if (code === 0) resolve();
      else reject(new Error(`ffmpeg failed (code ${code}): ${stderr.trim()}`));
    });
  });

  const pcm = await fs.readFile(outPath);
  // Best-effort cleanup
  await fs.rm(tmpDir, { recursive: true, force: true });

  if (!pcm.length) throw new Error('ffmpeg produced empty PCM output');
  return { pcm, sampleRateHz };
}

function targetLangToTtsLanguageCode(targetLang: TargetLang): string {
  switch (targetLang) {
    case 'en':
      return 'en-US';
    case 'zh':
      // TTS uses Mandarin as cmn-CN.
      return 'cmn-CN';
    case 'ar-EG':
      // Best-effort: Google TTS commonly provides ar-XA voices.
      return 'ar-XA';
    case 'hi':
      return 'hi-IN';
    case 'fr':
      return 'fr-FR';
    case 'es':
      return 'es-ES';
  }
}

function voiceGenderToSsml(g: VoiceGender): ttsProtos.google.cloud.texttospeech.v1.SsmlVoiceGender {
  switch (g) {
    case 'male':
      return ttsProtos.google.cloud.texttospeech.v1.SsmlVoiceGender.MALE;
    case 'female':
      return ttsProtos.google.cloud.texttospeech.v1.SsmlVoiceGender.FEMALE;
    case 'auto':
      return ttsProtos.google.cloud.texttospeech.v1.SsmlVoiceGender.SSML_VOICE_GENDER_UNSPECIFIED;
  }
}

function buildTranslationPrompt(targetLang: TargetLang, transcript: string): { system: string; user: string } {
  const commonRules =
    'You are a professional translator. Translate the input exactly.\n' +
    '- Preserve meaning, names, numbers, and proper nouns.\n' +
    '- Do not add commentary, explanations, or extra text.\n' +
    '- Output only the translation.\n';

  if (targetLang === 'ar-EG') {
    return {
      system:
        commonRules +
        'Translate into Egyptian Arabic (Masri), natural and conversational.\n' +
        'Do NOT use Modern Standard Arabic (MSA).\n',
      user: `Text to translate:\n${transcript}`
    };
  }

  const langName: Record<TargetLang, string> = {
    en: 'English',
    zh: 'Mandarin Chinese',
    'ar-EG': 'Egyptian Arabic',
    hi: 'Hindi',
    fr: 'French',
    es: 'Spanish'
  };

  return {
    system: commonRules + `Translate into ${langName[targetLang]}.\n`,
    user: `Text to translate:\n${transcript}`
  };
}

function targetLangToTranslateCode(targetLang: TargetLang): string {
  switch (targetLang) {
    case 'en':
      return 'en';
    case 'zh':
      return 'zh-CN';
    case 'ar-EG':
      // Cloud Translate doesn't support region-specific Egyptian Arabic; use generic Arabic.
      return 'ar';
    case 'hi':
      return 'hi';
    case 'fr':
      return 'fr';
    case 'es':
      return 'es';
  }
}

function sttLangToTranslateSource(detectedLang?: string): string | undefined {
  // Speech-to-Text returns BCP-47-ish codes (e.g., en-US, fr-FR, ar-EG, hi-IN, cmn-Hans-CN).
  // Cloud Translate sourceLanguageCode expects ISO language codes (e.g., en, fr, ar, hi, zh).
  if (!detectedLang) return undefined;
  const raw = detectedLang.trim();
  if (!raw) return undefined;

  const lower = raw.toLowerCase();
  if (lower.startsWith('cmn')) return 'zh';

  // Prefer the primary language subtag.
  const primary = raw.split(/[-_]/)[0]?.toLowerCase();
  if (!primary) return undefined;
  if (primary === 'en' || primary === 'fr' || primary === 'es' || primary === 'hi' || primary === 'ar' || primary === 'zh') {
    return primary;
  }
  return undefined;
}

async function translateWithCloudTranslate(
  targetLang: TargetLang,
  transcript: string,
  detectedLang?: string
): Promise<string> {
  if (!GCP_PROJECT) throw new Error('GCP_PROJECT is required for Cloud Translate');

  // Important: do NOT short-circuit when targetLang is 'en'. With STT autodetect,
  // the transcript may be Arabic/French/etc and still needs translation to English.
  // We only skip translation when we are confident the transcript is already English.
  const sourceLang = sttLangToTranslateSource(detectedLang);
  if (targetLang === 'en' && sourceLang === 'en') return transcript;

  const client = new translateV3.TranslationServiceClient();
  const parent = `projects/${GCP_PROJECT}/locations/global`;

  const [resp] = await client.translateText({
    parent,
    contents: [transcript],
    mimeType: 'text/plain',
    targetLanguageCode: targetLangToTranslateCode(targetLang),
    ...(sourceLang ? { sourceLanguageCode: sourceLang } : {})
  });

  const translated = resp.translations?.[0]?.translatedText?.trim() || '';
  if (!translated) throw new Error('Cloud Translate returned empty translation');
  return translated;
}

type SpeechLanguageSet = {
  primary: string;
  alternatives: string[];
};

type TranscriptionResult = {
  transcript: string;
  detectedLang?: string;
  confidence: number;
};

type SpeechDetectStrategy = 'per-language' | 'sets';

function getSpeechDetectStrategy(): SpeechDetectStrategy {
  const v = (process.env.SPEECH_DETECT_STRATEGY || '').trim().toLowerCase();
  if (v === 'sets') return 'sets';
  // Default to per-language because it's significantly more reliable for
  // non-English audio and doesn't depend on STT's "alternatives" detection behavior.
  return 'per-language';
}

function parseSpeechLanguagesFromEnv(): string[] {
  // Example:
  //   SPEECH_LANGUAGES="en-US,fr-FR,es-ES,ar-EG,hi-IN,cmn-Hans-CN"
  const raw = (process.env.SPEECH_LANGUAGES || '').trim();
  const defaults = ['en-US', 'fr-FR', 'es-ES', 'ar-EG', 'hi-IN', 'cmn-Hans-CN'];

  const codes = (raw ? raw.split(',') : defaults).map((x) => x.trim()).filter(Boolean);
  const seen = new Set<string>();
  const uniq = codes.filter((c) => (seen.has(c) ? false : (seen.add(c), true)));
  return uniq.length ? uniq : defaults;
}

function getSpeechRecognitionModel(): string | undefined {
  // Optional. If unset, Speech-to-Text chooses a model.
  // Common values in v1 include: "default", "phone_call", "video", "command_and_search".
  const raw = (process.env.SPEECH_RECOGNITION_MODEL || '').trim();
  return raw || undefined;
}

function parseSpeechLanguageSetsFromEnv(): SpeechLanguageSet[] {
  // Speech-to-Text v1 supports up to 3 alternativeLanguageCodes.
  // We also support multiple "sets" (passes) separated by ';' to cover more languages.
  // Example:
  //   SPEECH_LANGUAGE_SETS="en-US,fr-FR,es-ES,ar-EG;en-US,hi-IN,cmn-Hans-CN,ar-EG"
  const raw = (process.env.SPEECH_LANGUAGE_SETS || '').trim();

  const defaultSets = [
    // Common: English / French / Spanish / Arabic (Egypt)
    ['en-US', 'fr-FR', 'es-ES', 'ar-EG'],
    // Second pass: English / Hindi / Mandarin / Arabic (Egypt)
    ['en-US', 'hi-IN', 'cmn-Hans-CN', 'ar-EG']
  ];

  const sets = (raw ? raw.split(';') : defaultSets.map((s) => s.join(',')))
    .map((s) => s.split(',').map((x) => x.trim()).filter(Boolean))
    .filter((codes) => codes.length > 0)
    .map((codes) => {
      // De-dupe while preserving order
      const seen = new Set<string>();
      const uniq = codes.filter((c) => (seen.has(c) ? false : (seen.add(c), true)));
      const primary = uniq[0];
      const alternatives = uniq.slice(1, 4); // max 3
      return { primary, alternatives } satisfies SpeechLanguageSet;
    })
    .filter((s) => Boolean(s.primary));

  // Always keep at least one set.
  return sets.length ? sets : [{ primary: 'en-US', alternatives: ['fr-FR', 'es-ES', 'ar-EG'] }];
}

function scoreTranscription(r: TranscriptionResult): number {
  // Confidence is the primary signal when present.
  // Add a tiny bonus for longer transcripts to break ties.
  const lengthBonus = Math.min(r.transcript.length, 4000) / 4000 * 0.05;
  return (r.transcript ? 1 : 0) + r.confidence + lengthBonus;
}

async function recognizeWithLanguageSet(
  speech: SpeechClient,
  pcm: Buffer,
  sampleRateHz: number,
  set: SpeechLanguageSet
): Promise<TranscriptionResult> {
  const model = getSpeechRecognitionModel();
  const [resp] = await speech.recognize({
    config: {
      encoding: 'LINEAR16',
      sampleRateHertz: sampleRateHz,
      languageCode: set.primary,
      alternativeLanguageCodes: set.alternatives,
      enableAutomaticPunctuation: true,
      audioChannelCount: 1,
      ...(model ? { model } : {})
    },
    audio: {
      content: pcm.toString('base64')
    }
  });

  const results = resp.results || [];

  const parts = results
    .map((r) => r.alternatives?.[0]?.transcript || '')
    .filter(Boolean);

  const transcript = parts.join(' ').trim();

  const confidence = Math.max(
    0,
    ...results
      .map((r) => r.alternatives?.[0]?.confidence)
      .filter((c): c is number => typeof c === 'number')
  );

  // When alternativeLanguageCodes is used, results may include a detected language code.
  const detectedLang = results.map((r) => (r as unknown as { languageCode?: string }).languageCode).find(Boolean);

  return { transcript, detectedLang, confidence };
}

async function recognizeSingleLanguage(
  speech: SpeechClient,
  pcm: Buffer,
  sampleRateHz: number,
  languageCode: string
): Promise<TranscriptionResult> {
  const model = getSpeechRecognitionModel();
  const [resp] = await speech.recognize({
    config: {
      encoding: 'LINEAR16',
      sampleRateHertz: sampleRateHz,
      languageCode,
      enableAutomaticPunctuation: true,
      audioChannelCount: 1,
      ...(model ? { model } : {})
    },
    audio: {
      content: pcm.toString('base64')
    }
  });

  const results = resp.results || [];
  const parts = results.map((r) => r.alternatives?.[0]?.transcript || '').filter(Boolean);
  const transcript = parts.join(' ').trim();

  const confidence = Math.max(
    0,
    ...results
      .map((r) => r.alternatives?.[0]?.confidence)
      .filter((c): c is number => typeof c === 'number')
  );

  // In single-language mode, we know which language we requested.
  return { transcript, detectedLang: languageCode, confidence };
}

async function transcribeWithSpeechToText(
  pcm: Buffer,
  sampleRateHz: number
): Promise<{ transcript: string; detectedLang?: string }> {
  const speech = new SpeechClient();
  const strategy = getSpeechDetectStrategy();

  let best: TranscriptionResult | null = null;

  if (strategy === 'sets') {
    const sets = parseSpeechLanguageSetsFromEnv();
    for (const set of sets) {
      const r = await recognizeWithLanguageSet(speech, pcm, sampleRateHz, set);
      if (!best || scoreTranscription(r) > scoreTranscription(best)) best = r;
      if (r.transcript && r.confidence >= 0.8) break;
    }
  } else {
    const langs = parseSpeechLanguagesFromEnv();
    for (const lang of langs) {
      const r = await recognizeSingleLanguage(speech, pcm, sampleRateHz, lang);
      if (!best || scoreTranscription(r) > scoreTranscription(best)) best = r;
      if (r.transcript && r.confidence >= 0.8) break;
    }
  }

  const transcript = best?.transcript?.trim() || '';
  if (!transcript) throw new Error('Speech-to-Text returned empty transcript');
  return { transcript, detectedLang: best?.detectedLang };
}

async function translateWithGemini(targetLang: TargetLang, transcript: string, detectedLang?: string): Promise<string> {
  // Same rationale as Cloud Translate: don't assume English target means "no translation".
  const sourceLang = sttLangToTranslateSource(detectedLang);
  if (targetLang === 'en' && sourceLang === 'en') return transcript;

  // Prefer Gemini if available; fall back to Cloud Translate if the model/location isn't enabled.
  try {
    if (!GCP_PROJECT) throw new Error('GCP_PROJECT is required for Vertex AI');
    const vertex = new VertexAI({ project: GCP_PROJECT, location: VERTEX_LOCATION });
    const model = vertex.getGenerativeModel({ model: GEMINI_MODEL });

    const { system, user } = buildTranslationPrompt(targetLang, transcript);

    const resp = await model.generateContent({
      contents: [{ role: 'user', parts: [{ text: user }] }],
      systemInstruction: { role: 'system', parts: [{ text: system }] },
      generationConfig: {
        temperature: 0.2,
        maxOutputTokens: 1024
      }
    });

    const text = resp.response.candidates?.[0]?.content?.parts
      ?.map((p) => ('text' in p ? (p as any).text : ''))
      .join('')
      .trim();

    if (!text) throw new Error('Gemini returned empty translation');
    return text;
  } catch (e: any) {
    const msg = e?.message || String(e);
    console.warn('[translate] Gemini failed; falling back to Cloud Translate:', msg);
    return translateWithCloudTranslate(targetLang, transcript, detectedLang);
  }
}

async function synthesizeTtsMp3(targetLang: TargetLang, voiceGender: VoiceGender, text: string): Promise<Buffer> {
  const tts = new textToSpeech.TextToSpeechClient();

  const languageCode = targetLangToTtsLanguageCode(targetLang);
  const ssmlGender = voiceGenderToSsml(voiceGender);

  const [resp] = await tts.synthesizeSpeech({
    input: { text },
    voice: {
      languageCode,
      ssmlGender
    },
    audioConfig: {
      audioEncoding: 'MP3'
    }
  });

  const audio = resp.audioContent;
  if (!audio || (typeof audio === 'string' && audio.length === 0)) {
    throw new Error('Text-to-Speech returned empty audio');
  }

  return Buffer.isBuffer(audio) ? audio : Buffer.from(audio as string, 'base64');
}

async function initFirebaseAdminOnce() {
  if (admin.apps.length) return;
  if (FIREBASE_PROJECT_ID) {
    admin.initializeApp({ projectId: FIREBASE_PROJECT_ID });
  } else {
    admin.initializeApp();
  }
}

const app = express();
app.disable('x-powered-by');
app.use(express.json({ limit: '1mb' }));

app.get('/healthz', (_req, res) => res.status(200).send('ok'));

app.post('/translateSpeak', async (req, res) => {
  try {
    assertEnvBasics();
    await initFirebaseAdminOnce();

    const body = req.body as Partial<TranslateSpeakRequest>;
    if (!body.audioUrl || typeof body.audioUrl !== 'string') return jsonError(res, 400, 'audioUrl is required');
    if (!body.targetLang || typeof body.targetLang !== 'string') return jsonError(res, 400, 'targetLang is required');
    if (!body.voiceGender || typeof body.voiceGender !== 'string') return jsonError(res, 400, 'voiceGender is required');

    const targetLang = body.targetLang as TargetLang;
    const voiceGender = body.voiceGender as VoiceGender;

    const allowedLangs: TargetLang[] = ['en', 'zh', 'ar-EG', 'hi', 'fr', 'es'];
    const allowedGenders: VoiceGender[] = ['male', 'female', 'auto'];
    if (!allowedLangs.includes(targetLang)) return jsonError(res, 400, 'Invalid targetLang');
    if (!allowedGenders.includes(voiceGender)) return jsonError(res, 400, 'Invalid voiceGender');

    // Auth
    const auth = await verifyFirebaseAuth(req);
    if (!auth) {
      if (!ALLOW_INSECURE_DEV_AUTH) return jsonError(res, 401, 'Missing/invalid Firebase ID token');
      console.warn('[auth] ALLOW_INSECURE_DEV_AUTH enabled; bypassing auth');
    }

    // 1) Download audio
    const { bytes, contentType } = await fetchBytes(body.audioUrl);

    // 2) Decode/transcode -> PCM
    const { pcm, sampleRateHz } = await runFfmpegToPcmS16le(bytes);

    // 3) Speech-to-Text (auto-detect from a small set of possible languages)
    const { transcript, detectedLang } = await transcribeWithSpeechToText(pcm, sampleRateHz);

    // 4) Translate via Gemini
    const translation = await translateWithGemini(targetLang, transcript, detectedLang);

    // 5) TTS
    const mp3 = await synthesizeTtsMp3(targetLang, voiceGender, translation);

    const payload: TranslateSpeakResponse = {
      transcript,
      detectedLang,
      translation,
      ttsAudioBase64: mp3.toString('base64'),
      ttsMime: 'audio/mpeg'
    };

    // Add a short cache bust id for debugging (not stored anywhere)
    res.setHeader('x-request-id', crypto.randomUUID());
    res.status(200).json(payload);
  } catch (e: any) {
    console.error('[translateSpeak] error', e);
    return jsonError(res, 500, e?.message || 'Internal error');
  }
});

app.listen(PORT, () => {
  console.log(`[boot] voice-translate listening on :${PORT}`);
});
