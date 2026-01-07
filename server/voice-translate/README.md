# VOICE Translate + Speak (Cloud Run)

A minimal **Node.js + TypeScript + Express** service for VOICE that:

1) downloads memo audio from `audioUrl`
2) transcribes with **Cloud Speech-to-Text**
3) translates with **Vertex AI Gemini** (Egyptian Arabic/Masri for `ar-EG`)
4) synthesizes MP3 with **Cloud Text-to-Speech**

It returns ephemeral results (no database writes).

## Endpoint

`POST /translateSpeak`

Request:
```json
{
  "audioUrl": "https://...",
  "targetLang": "en|zh|ar-EG|hi|fr|es",
  "voiceGender": "male|female|auto"
}
```

Response:
```json
{
  "transcript": "...",
  "translation": "...",
  "ttsAudioBase64": "...",
  "ttsMime": "audio/mpeg"
}
```

Auth:
- Android sends Firebase ID token: `Authorization: Bearer <token>`
- Server verifies with Firebase Admin SDK
- If invalid -> `401`

## Configuration (env vars)

- `GCP_PROJECT` (required for Vertex)
- `GCP_REGION` (recommended)
- `VERTEX_LOCATION` (default: `us-central1`)
- `GEMINI_MODEL` (default: `gemini-1.5-pro`)
- `FIREBASE_PROJECT_ID` (optional)
- `ALLOW_INSECURE_DEV_AUTH` (optional, default `false`)

## Local run

Requires:
- Node 20+
- `ffmpeg`
- Google credentials (ADC) with access to Speech/TTS/Vertex

```bash
cd server/voice-translate
npm i

# Option A: use gcloud ADC
# gcloud auth application-default login

export GCP_PROJECT="YOUR_PROJECT_ID"
export VERTEX_LOCATION="us-central1"
export FIREBASE_PROJECT_ID="YOUR_FIREBASE_PROJECT_ID"   # optional

npm run dev
```

Health:
```bash
curl -s http://localhost:8080/healthz
```

## Google Cloud deployment (Cloud Run)

### 1) Enable APIs
Enable these APIs in Cloud Console (or via `gcloud services enable`):
- Vertex AI API
- Cloud Speech-to-Text API
- Cloud Text-to-Speech API
- Cloud Run API
- Artifact Registry API
- Cloud Build API
- (optional) IAM Service Account Credentials API

Command:
```bash
gcloud config set project YOUR_PROJECT_ID

gcloud services enable \
  aiplatform.googleapis.com \
  speech.googleapis.com \
  texttospeech.googleapis.com \
  run.googleapis.com \
  artifactregistry.googleapis.com \
  cloudbuild.googleapis.com \
  iamcredentials.googleapis.com
```

### 2) Create Artifact Registry repo (Docker)
```bash
export PROJECT_ID="YOUR_PROJECT_ID"
export REGION="us-central1"   # pick one
export REPO="voice-docker"

gcloud artifacts repositories create "$REPO" \
  --repository-format=docker \
  --location="$REGION" \
  --description="VOICE containers"
```

### 3) Build & push container image (Cloud Build)
```bash
cd server/voice-translate

gcloud builds submit \
  --tag "$REGION-docker.pkg.dev/$PROJECT_ID/$REPO/voice-translate:latest"
```

### 4) Create a dedicated service account (recommended)
```bash
export SA_NAME="voice-translate-sa"

gcloud iam service-accounts create "$SA_NAME" \
  --display-name="VOICE Translate Cloud Run"

export SA_EMAIL="$SA_NAME@$PROJECT_ID.iam.gserviceaccount.com"
```

### 5) Grant minimal IAM permissions
```bash
# Vertex AI
gcloud projects add-iam-policy-binding "$PROJECT_ID" \
  --member="serviceAccount:$SA_EMAIL" \
  --role="roles/aiplatform.user"

# Speech-to-Text
gcloud projects add-iam-policy-binding "$PROJECT_ID" \
  --member="serviceAccount:$SA_EMAIL" \
  --role="roles/speech.client"

# Text-to-Speech
gcloud projects add-iam-policy-binding "$PROJECT_ID" \
  --member="serviceAccount:$SA_EMAIL" \
  --role="roles/texttospeech.user"
```

### 6) Deploy to Cloud Run
Prefer authenticated service:
```bash
gcloud run deploy voice-translate \
  --image "$REGION-docker.pkg.dev/$PROJECT_ID/$REPO/voice-translate:latest" \
  --region "$REGION" \
  --service-account "$SA_EMAIL" \
  --no-allow-unauthenticated \
  --set-env-vars \
    GCP_PROJECT="$PROJECT_ID",GCP_REGION="$REGION",VERTEX_LOCATION="$REGION",GEMINI_MODEL="gemini-1.5-pro"
```

If you need to test quickly without Firebase auth (NOT recommended):
```bash
gcloud run deploy voice-translate \
  --image "$REGION-docker.pkg.dev/$PROJECT_ID/$REPO/voice-translate:latest" \
  --region "$REGION" \
  --allow-unauthenticated \
  --set-env-vars \
    GCP_PROJECT="$PROJECT_ID",VERTEX_LOCATION="$REGION",ALLOW_INSECURE_DEV_AUTH="true"
```

### 7) Get the Cloud Run URL
```bash
gcloud run services describe voice-translate \
  --region "$REGION" \
  --format="value(status.url)"
```

Paste that URL into the Android config (see client code TODO).

### 8) Logging / debugging
Cloud Run logs are in Cloud Logging.
CLI:
```bash
gcloud run services logs read voice-translate \
  --region "$REGION" \
  --limit 200
```

## Troubleshooting

- **401**: missing/invalid Firebase ID token. Confirm the Android user is signed in and the request includes `Authorization: Bearer <token>`.
- **STT errors**: the service converts M4A/AAC to PCM via `ffmpeg`. If `ffmpeg` fails, check that the audio URL is reachable from Cloud Run.
- **Vertex errors**: ensure `GCP_PROJECT` is set and service account has `roles/aiplatform.user`.

## TODO
- TODO(client+server): Add explicit source language selection/detection for Speech-to-Text.
- TODO(client): Save translations later (not implemented by request).
