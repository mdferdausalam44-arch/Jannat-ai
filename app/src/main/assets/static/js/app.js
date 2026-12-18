// JANNAT AI - Gemini Voice Chat

const micButton = document.querySelector(".mic");
const messageBox = document.querySelector(".message");
const cameraActionButton = document.getElementById("camera-action");
const contactActionButton = document.getElementById("contact-action");
const callActionButton = document.getElementById("call-action");
const smsActionButton = document.getElementById("sms-action");
const notificationActionButton = document.getElementById("notification-action");
const notificationAccessStatus = document.getElementById("notification-access-status");
const notificationReadAloudToggle = document.getElementById("notification-read-aloud");
const trustedContactActionButton = document.getElementById("trusted-contact-action");
const trustedContactsStatus = document.getElementById("trusted-contacts-status");
const phoneNumberInput = document.getElementById("phone-number");
const smsMessageInput = document.getElementById("sms-message");
const selectedContactLabel = document.getElementById("selected-contact");


let busy = false;
let browserSpeakSequence = 0;

let geminiTtsRequestSequence = 0;
let geminiSpeechAudio = null;
let geminiSpeechObjectUrl = null;
let geminiSpeechResolve = null;

function stopGeminiAudio() {
  const pendingResolve = geminiSpeechResolve;
  geminiSpeechResolve = null;

  if (geminiSpeechAudio) {
    geminiSpeechAudio.onended = null;
    geminiSpeechAudio.onerror = null;
    try {
      geminiSpeechAudio.pause();
      geminiSpeechAudio.currentTime = 0;
      geminiSpeechAudio.removeAttribute("src");
      geminiSpeechAudio.load();
    } catch (error) {}
    geminiSpeechAudio = null;
  }

  if (geminiSpeechObjectUrl) {
    URL.revokeObjectURL(geminiSpeechObjectUrl);
    geminiSpeechObjectUrl = null;
  }

  if (pendingResolve) pendingResolve(false);
}

const chatBox = document.createElement("div");
chatBox.style.cssText =
  "width:100%;max-width:500px;margin-top:20px;max-height:220px;overflow-y:auto;text-align:left;";
messageBox.after(chatBox);

function addMessage(text, who) {
  const item = document.createElement("div");
  item.textContent = (who === "me" ? "তুমি: " : "জান্নাত: ") + text;
  item.style.cssText =
    "padding:10px;margin:8px 0;border-radius:12px;background:" +
    (who === "me" ? "#12343b" : "#10252e") +
    ";color:#d9fffa;line-height:1.6;overflow-wrap:anywhere;";
  chatBox.appendChild(item);
  chatBox.scrollTop = chatBox.scrollHeight;
  return item;
}

let nativeSpeechQueue = [];
let nativeSpeechQueueIndex = 0;
let nativeSpeechQueueSequence = 0;

function splitMixedSpeech(text) {
  const matches = [...text.matchAll(/[\u0980-\u09FF]+|[A-Za-z]+(?:['’][A-Za-z]+)*/g)];
  if (!matches.length) {
    return [{ text, language: "en-US" }];
  }

  const segments = [];
  let previousEnd = 0;

  for (const match of matches) {
    const word = match[0];
    const start = match.index;
    const language = /[\u0980-\u09FF]/.test(word) ? "bn-IN" : "en-US";

    if (!segments.length) {
      segments.push({ text: text.slice(0, start) + word, language });
    } else if (segments[segments.length - 1].language === language) {
      segments[segments.length - 1].text += text.slice(previousEnd, start) + word;
    } else {
      segments[segments.length - 1].text += text.slice(previousEnd, start);
      segments.push({ text: word, language });
    }

    previousEnd = start + word.length;
  }

  segments[segments.length - 1].text += text.slice(previousEnd);
  return segments.filter(segment => segment.text.trim());
}

let nativeSpeechQueueRate = 0.84;
let nativeSpeechQueuePitch = 1.12;

function cancelNativeSpeechQueue() {
  nativeSpeechQueueSequence++;
  nativeSpeechQueue = [];
  nativeSpeechQueueIndex = 0;
  geminiTtsRequestSequence++;
  stopGeminiAudio();

  try {
    if (window.JannatNativeVoice &&
        typeof window.JannatNativeVoice.stopSpeaking === "function") {
      window.JannatNativeVoice.stopSpeaking();
    }
  } catch (error) {}
}

function speakNextNativeSegment(sequence) {
  if (sequence !== nativeSpeechQueueSequence) return;

  if (nativeSpeechQueueIndex >= nativeSpeechQueue.length) {
    nativeSpeechQueue = [];
    nativeSpeechQueueIndex = 0;
    setAvatarState("idle");
    return;
  }

  const segment = nativeSpeechQueue[nativeSpeechQueueIndex];
  try {
    window.JannatNativeVoice.speak(
      segment.text,
      segment.language,
      nativeSpeechQueueRate,
      nativeSpeechQueuePitch
    );
  } catch (error) {
    cancelNativeSpeechQueue();
    setAvatarState("idle");
    messageBox.textContent = "ভয়েস চালাতে সমস্যা হয়েছে।";
  }
}

function startNativeSpeechQueue(segments, rate, pitch) {
  cancelNativeSpeechQueue();
  nativeSpeechQueue = segments;
  nativeSpeechQueueIndex = 0;
  nativeSpeechQueueRate = rate;
  nativeSpeechQueuePitch = pitch;
  speakNextNativeSegment(nativeSpeechQueueSequence);
}

const jannatVoiceStyles = {
  happy:        { rate: 0.88, pitch: 1.16 },
  playful:      { rate: 0.90, pitch: 1.18 },
  shy:          { rate: 0.86, pitch: 1.13 },
  caring:       { rate: 0.80, pitch: 1.08 },
  mildly_angry: { rate: 0.86, pitch: 1.10 },
  sad:          { rate: 0.82, pitch: 1.06 },
  jealous:      { rate: 0.89, pitch: 1.15 },
  neutral:      { rate: 0.84, pitch: 1.12 }
};

function fallbackDeviceSpeech(cleanText, emotion, speakSequence, requestSequence) {
  if (
    requestSequence !== geminiTtsRequestSequence ||
    speakSequence !== browserSpeakSequence
  ) return;

  geminiTtsRequestSequence++;
  stopGeminiAudio();

  const style = jannatVoiceStyles[emotion] || jannatVoiceStyles.neutral;
  const isBangla = /[\u0980-\u09FF]/.test(cleanText);
  const languageTag = isBangla ? "bn-IN" : "en-US";

  if (window.JannatNativeVoice) {
    startNativeSpeechQueue(
      splitMixedSpeech(cleanText),
      style.rate,
      style.pitch
    );
    return;
  }

  if (!("speechSynthesis" in window)) {
    setAvatarState("idle");
    return;
  }

  const utterance = new SpeechSynthesisUtterance(cleanText);
  utterance.lang = languageTag;
  utterance.rate = style.rate;
  utterance.pitch = style.pitch;

  utterance.onstart = () => {
    if (speakSequence === browserSpeakSequence) setAvatarState("speaking");
  };
  utterance.onend = () => {
    if (speakSequence === browserSpeakSequence) setAvatarState("idle");
  };
  utterance.onerror = () => {
    if (speakSequence === browserSpeakSequence) setAvatarState("idle");
  };

  const selectVoice = () => {
    if (speakSequence !== browserSpeakSequence) return;

    const voices = speechSynthesis.getVoices();
    const matching = voices.filter(v =>
      v.lang && v.lang.toLowerCase().startsWith(isBangla ? "bn" : "en")
    );
    const selected = matching.find(v =>
      /(female|woman|zira|samantha|susan|karen|victoria|aria|jenny)/i.test(v.name)
    ) || matching.find(v => v.default) || matching[0];

    if (selected) utterance.voice = selected;
    speechSynthesis.speak(utterance);
  };

  if (speechSynthesis.getVoices().length) {
    selectVoice();
  } else {
    speechSynthesis.addEventListener("voiceschanged", selectVoice, { once: true });
  }
}


function splitGeminiTtsSegments(text) {
  const parts = String(text || "").match(
    /[^.!?।]+[.!?।]+["'”’)}\]]*|[^.!?।]+$/g
  ) || [];

  return parts.map(part => part.trim()).filter(Boolean);
}

async function fetchGeminiTTSBlob(
  text, emotion, speakSequence, requestSequence
) {
  const response = await fetch("/api/tts", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    credentials: "same-origin",
    body: JSON.stringify({ text, emotion })
  });

  if (!response.ok) throw new Error("Gemini TTS request failed");

  const blob = await response.blob();

  if (
    requestSequence !== geminiTtsRequestSequence ||
    speakSequence !== browserSpeakSequence
  ) return null;

  if (!blob.size) throw new Error("Empty Gemini audio");
  return blob;
}

function playGeminiTTSBlob(blob, speakSequence, requestSequence) {
  return new Promise((resolve, reject) => {
    if (
      requestSequence !== geminiTtsRequestSequence ||
      speakSequence !== browserSpeakSequence
    ) {
      resolve(false);
      return;
    }

    stopGeminiAudio();
    geminiSpeechResolve = resolve;
    geminiSpeechObjectUrl = URL.createObjectURL(blob);

    const audio = new Audio(geminiSpeechObjectUrl);
    geminiSpeechAudio = audio;

    audio.onplay = () => {
      if (speakSequence === browserSpeakSequence) {
        setAvatarState("speaking");
      }
    };

    audio.onended = () => {
      if (geminiSpeechResolve === resolve) geminiSpeechResolve = null;
      if (speakSequence === browserSpeakSequence) setAvatarState("idle");
      stopGeminiAudio();
      resolve(true);
    };

    audio.onerror = () => {
      if (geminiSpeechResolve === resolve) geminiSpeechResolve = null;
      stopGeminiAudio();
      reject(new Error("Gemini audio playback failed"));
    };

    audio.play().catch(error => {
      if (geminiSpeechAudio === audio) {
        if (geminiSpeechResolve === resolve) geminiSpeechResolve = null;
        stopGeminiAudio();
        reject(error);
      }
    });
  });
}

async function playGeminiTTS(
  cleanText, emotion, speakSequence, requestSequence
) {
  const segments = splitGeminiTtsSegments(cleanText);
  if (!segments.length) return;

  let blob = await fetchGeminiTTSBlob(
    segments[0], emotion, speakSequence, requestSequence
  );

  if (!blob) return;

  for (let i = 0; i < segments.length; i++) {
    if (
      requestSequence !== geminiTtsRequestSequence ||
      speakSequence !== browserSpeakSequence
    ) return;

    const nextAudioPromise = i + 1 < segments.length
      ? fetchGeminiTTSBlob(
          segments[i + 1], emotion, speakSequence, requestSequence
        ).then(value => ({ value }), error => ({ error }))
      : null;

    const played = await playGeminiTTSBlob(
      blob, speakSequence, requestSequence
    );

    if (!played) return;

    if (nextAudioPromise) {
      const nextResult = await nextAudioPromise;
      if (nextResult.error) throw nextResult.error;
      blob = nextResult.value;
      if (!blob) return;
    }
  }

  if (speakSequence === browserSpeakSequence) {
    setAvatarState("idle");
  }
}

function speak(text, emotion = "neutral") {
  const cleanText = String(text || "")
    .replace(/\p{Extended_Pictographic}/gu, "")
    .trim();

  if (!cleanText) return;

  const speakSequence = ++browserSpeakSequence;
  if (typeof noteUserActivity === "function") noteUserActivity();

  cancelNativeSpeechQueue();

  if ("speechSynthesis" in window) {
    speechSynthesis.cancel();
  }

  geminiTtsRequestSequence++;
  stopGeminiAudio();
  const requestSequence = geminiTtsRequestSequence;

  playGeminiTTS(cleanText, emotion, speakSequence, requestSequence)
    .catch(() => {
      fallbackDeviceSpeech(
        cleanText,
        emotion,
        speakSequence,
        requestSequence
      );
    });
}

async function sendToJannat(text, imageData = null) {
  if (busy || (!text.trim() && !imageData)) return;

  if (typeof noteUserActivity === "function") noteUserActivity();
  busy = true;
  addMessage(text, "me");
  messageBox.textContent = imageData
    ? "ছবি বিশ্লেষণ করে উত্তর তৈরি হচ্ছে…"
    : "জান্নাত তোমার কথা শুনেছে, উত্তর তৈরি করছে…";

  const waiting = addMessage("একটু অপেক্ষা করো…", "jannat");

  try {
    let chatMessage = text;
    if (pendingCheckinQuestion) {
      const checkinAge = Date.now() - pendingCheckinQuestion.time;
      if (checkinAge >= 0 && checkinAge < 15 * 60 * 1000 && text.trim()) {
        chatMessage =
          "জান্নাতের আগের Check-in প্রশ্ন ছিল: " +
          pendingCheckinQuestion.text +
          "\nব্যবহারকারীর উত্তর: " + text;
      }
      pendingCheckinQuestion = null;
    }
    const payload = { message: chatMessage };
    if (imageData) {
      payload.image_data = imageData;
      payload.image_mime_type = "image/jpeg";
    }

    const response = await fetch("/api/chat", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload)
    });

    const data = await response.json();

    if (!response.ok) {
      throw new Error(data.error || "সার্ভারে সমস্যা হয়েছে।");
    }

    waiting.textContent = "জান্নাত: " + data.answer;
    const timing = data.timings;
    messageBox.textContent = timing
      ? `সময়: মোট ${timing.total}s | Gemini ${timing.gemini}s | মেমোরি ${timing.context}s`
      : "জান্নাত তোমাকে উত্তর দিয়েছে ❤️";
    speak(data.answer, data.assistant_tone || "neutral");

  } catch (error) {
    waiting.textContent = "সমস্যা: " + error.message;
    messageBox.textContent = "আবার চেষ্টা করো।";
    if (currentAvatarState === "processing") {
      setAvatarState("idle");
    }
    micButton.textContent = "🎙";
  } finally {
    busy = false;
    maybeResumeWakeListening();
  }
}

window.JannatActionCallbacks = {
  onCameraResult(encodedImage) {
    if (typeof encodedImage !== "string" || !encodedImage.length) {
      messageBox.textContent = "ছবিটি পাওয়া যায়নি। আবার চেষ্টা করো।";
      return;
    }

    if (encodedImage.length > 11 * 1024 * 1024) {
      messageBox.textContent = "ছবিটি অনেক বড়। ছোট ছবি দিয়ে আবার চেষ্টা করো।";
      return;
    }

    sendToJannat("এই ছবিটি বিশ্লেষণ করে বলো কী দেখা যাচ্ছে।", encodedImage);
  },

  onContactSelected(contactJson) {
    try {
      const contact = JSON.parse(contactJson);
      const name = String(contact.name || "").trim();
      const number = String(contact.number || "").trim();

      if (!number) throw new Error("নম্বর পাওয়া যায়নি");

      phoneNumberInput.value = number;
      selectedContactLabel.textContent =
        name ? name + " — " + number : number;
      messageBox.textContent = "Contact নির্বাচিত হয়েছে। নম্বরটি যাচাই করো।";
    } catch (error) {
      messageBox.textContent = "Contact-এর তথ্য পড়া যায়নি। আবার নির্বাচন করো।";
    }
  },

  onTrustedContactAdded(contactsJson) {
    renderTrustedContacts(contactsJson);
    messageBox.textContent = "পরিচিত Contact ফোনে সংরক্ষণ হয়েছে।";
  },
  onTrustedContactsChanged(contactsJson) {
    renderTrustedContacts(contactsJson);
    messageBox.textContent = "পরিচিত Contact তালিকা আপডেট হয়েছে।";
  },

  onActionError(error) {
    const messages = {
      action_cancelled: "কাজটি বাতিল করা হয়েছে।",
      camera_image_too_large: "ছবিটি অনেক বড়। ছোট ছবি দিয়ে আবার চেষ্টা করো।",
      camera_image_unavailable: "ছবিটি পাওয়া যায়নি। আবার চেষ্টা করো।",
      camera_processing_failed: "ছবিটি প্রস্তুত করা যায়নি।",
      contact_not_selected: "কোনো Contact নির্বাচন করা হয়নি।",
      contact_not_found: "Contact পাওয়া যায়নি।",
      contact_read_failed: "Contact-এর তথ্য পড়া যায়নি।",
      invalid_phone_number: "ফোন নম্বরটি যাচাই করো।",
      dialer_unavailable: "এই ফোনে Dialer খোলা যাচ্ছে না।",
      sms_app_unavailable: "SMS অ্যাপ খোলা যাচ্ছে না।",
      camera_storage_unavailable: "ছবি রাখার জায়গা তৈরি করা যাচ্ছে না।",
      camera_unavailable: "Camera খোলা যাচ্ছে না।",
      contacts_unavailable: "Contact Picker খোলা যাচ্ছে না।",
      notification_settings_unavailable: "Notification Access সেটিংস খোলা যাচ্ছে না।",
      trusted_contact_save_failed: "পরিচিত Contact সংরক্ষণ করা যায়নি।",
      trusted_contact_remove_failed: "পরিচিত Contact মুছে ফেলা যায়নি।",
      trusted_contact_not_found: "এই নম্বরটি Trusted Contact তালিকায় পাওয়া যায়নি।"
    };
    messageBox.textContent =
      messages[error] || "ফোনের কাজটি সম্পন্ন করা যায়নি। আবার চেষ্টা করো।";
  }
};

function refreshNotificationAccessStatus() {
  if (!window.JannatNativeAction || !notificationAccessStatus) return;

  try {
    const enabled = window.JannatNativeAction.isNotificationAccessEnabled();

    if (!enabled) {
      notificationAccessStatus.textContent = "Notification Access: বন্ধ আছে";
      return;
    }

    const connected = window.JannatNativeAction.isNotificationListenerConnected();

    notificationAccessStatus.textContent = connected
      ? "Notification Access: চালু ও Listener সংযুক্ত"
      : "অনুমতি চালু আছে, Listener সংযোগের অপেক্ষায়";
  } catch (error) {
    notificationAccessStatus.textContent = "Notification Access: অবস্থা জানা যাচ্ছে না";
  }
}

notificationActionButton.addEventListener("click", () => {
  if (!window.JannatNativeAction) {
    messageBox.textContent = "Notification Access সুবিধা পাওয়া যাচ্ছে না।";
    return;
  }
  window.JannatNativeAction.openNotificationAccessSettings();
});




refreshNotificationAccessStatus();

if (notificationReadAloudToggle && window.JannatNativeAction) {
  try {
    notificationReadAloudToggle.checked =
      window.JannatNativeAction.isNotificationReadAloudEnabled();

    notificationReadAloudToggle.addEventListener("change", () => {
      const enabled = notificationReadAloudToggle.checked;
      window.JannatNativeAction.setNotificationReadAloudEnabled(enabled);
      messageBox.textContent = enabled
        ? "Notification পড়ে শোনানোর পছন্দ সংরক্ষিত হয়েছে।"
        : "Notification না পড়ার পছন্দ সংরক্ষিত হয়েছে।";
    });
  } catch (error) {
    notificationReadAloudToggle.checked = false;
    notificationReadAloudToggle.disabled = true;
  }
}

cameraActionButton.addEventListener("click", () => {
  if (busy) return;
  if (window.JannatNativeAction) {
    window.JannatNativeAction.capturePhoto();
  } else {
    messageBox.textContent = "Camera সুবিধা পাওয়া যাচ্ছে না।";
  }
});

contactActionButton.addEventListener("click", () => {
  if (window.JannatNativeAction) {
    window.JannatNativeAction.pickContact();
  } else {
    messageBox.textContent = "Contact সুবিধা পাওয়া যাচ্ছে না।";
  }
});

function renderTrustedContacts(contactsJson) {
  if (!trustedContactsStatus) return;

  try {
    const contacts = JSON.parse(contactsJson || "[]");
    trustedContactsStatus.replaceChildren();

    if (!Array.isArray(contacts) || contacts.length === 0) {
      trustedContactsStatus.textContent = "পরিচিত Contact: এখনো যোগ করা হয়নি";
      return;
    }

    const heading = document.createElement("div");
    heading.textContent = "পরিচিত Contact (" + contacts.length + ")";
    trustedContactsStatus.appendChild(heading);

    contacts.forEach(contact => {
      const name = String(contact.name || "").trim();
      const number = String(contact.number || "").trim();
      if (!number) return;

      const row = document.createElement("div");
      row.style.cssText = "display:flex;align-items:center;justify-content:space-between;gap:8px;margin-top:8px;";

      const label = document.createElement("span");
      label.textContent = name ? name + " — " + number : number;
      label.style.cssText = "overflow-wrap:anywhere;flex:1;";

      const remove = document.createElement("button");
      remove.type = "button";
      remove.textContent = "Remove";
      remove.className = "action-btn";
      remove.addEventListener("click", () => {
        if (!window.JannatNativeAction) {
          messageBox.textContent = "Trusted Contact সুবিধা পাওয়া যাচ্ছে না।";
          return;
        }
        if (window.confirm((name || number) + " কে Trusted Contact তালিকা থেকে মুছে ফেলব?")) {
          window.JannatNativeAction.removeTrustedContact(number);
        }
      });

      row.append(label, remove);
      trustedContactsStatus.appendChild(row);
    });
  } catch (error) {
    trustedContactsStatus.textContent = "পরিচিত Contact তালিকা পড়া যায়নি।";
  }
}
function refreshTrustedContacts() {
  if (!window.JannatNativeAction || !trustedContactsStatus) return;
  try {
    renderTrustedContacts(window.JannatNativeAction.getTrustedContacts());
  } catch (error) {
    trustedContactsStatus.textContent = "পরিচিত Contact তালিকা পাওয়া যাচ্ছে না।";
  }
}

trustedContactActionButton.addEventListener("click", () => {
  if (window.JannatNativeAction) {
    window.JannatNativeAction.pickTrustedContact();
  } else {
    messageBox.textContent = "Trusted Contact সুবিধা পাওয়া যাচ্ছে না।";
  }
});

refreshTrustedContacts();

callActionButton.addEventListener("click", () => {
  const number = phoneNumberInput.value.trim();
  if (!number) {
    messageBox.textContent = "আগে Contact নির্বাচন করো অথবা নম্বর লেখো।";
    return;
  }
  if (!window.JannatNativeAction) {
    messageBox.textContent = "Call সুবিধা পাওয়া যাচ্ছে না।";
    return;
  }
  if (window.confirm("এই নম্বরটি Dialer-এ খুলব?\n" + number)) {
    window.JannatNativeAction.openDialer(number);
  }
});

smsActionButton.addEventListener("click", () => {
  const number = phoneNumberInput.value.trim();
  const message = smsMessageInput.value.trim();

  if (!number) {
    messageBox.textContent = "আগে Contact নির্বাচন করো অথবা নম্বর লেখো।";
    return;
  }
  if (!message) {
    messageBox.textContent = "আগে SMS-এর লেখা লিখো।";
    return;
  }
  if (!window.JannatNativeAction) {
    messageBox.textContent = "SMS সুবিধা পাওয়া যাচ্ছে না।";
    return;
  }
  if (window.confirm("SMS অ্যাপে এই খসড়াটি খুলব?\nপাঠানোর আগে তুমি যাচাই করতে পারবে।")) {
    window.JannatNativeAction.composeSms(number, message);
  }
});

const SpeechRecognition =
  window.SpeechRecognition || window.webkitSpeechRecognition;

let currentAvatarState = "idle";

function setAvatarState(state) {
  const safeStates = ["idle", "listening", "processing", "speaking"];
  const nextState = safeStates.includes(state) ? state : "idle";
  currentAvatarState = nextState;
  document.body.dataset.jannatState = nextState;
  const avatar = document.querySelector(".core");
  if (avatar) avatar.dataset.state = nextState;
}

const wakeToggleButton = document.getElementById("wake-toggle");
let wakeListeningEnabled = false;
let nativeListening = false;
let nativeDictationActive = false;
let nativeDictationChunks = [];

function updateWakeToggle(enabled) {
  wakeListeningEnabled = !!enabled;
  if (!wakeToggleButton) return;
  wakeToggleButton.setAttribute("aria-pressed", String(wakeListeningEnabled));
  wakeToggleButton.textContent = wakeListeningEnabled
    ? "● Wake Listening চালু"
    : "○ Wake Listening বন্ধ";
}

function maybeResumeWakeListening() {
  if (!wakeListeningEnabled || busy || nativeDictationActive) return;
  if (window.JannatWakeControl) {
    window.JannatWakeControl.startWakeListening();
  }
}

window.JannatWakeCallbacks = {
  onNativeStateChanged(enabled) {
    updateWakeToggle(enabled);
  },
  onWakeDetected() {
    if (!wakeListeningEnabled || busy || nativeDictationActive
        || !window.JannatNativeVoice) return;
    nativeDictationChunks = [];
    nativeDictationActive = true;
    setAvatarState("listening");
    micButton.textContent = "🔴";
    messageBox.textContent = "জান্নাত তোমার কথা শুনছে…";
    try {
      window.JannatNativeVoice.startListening();
    } catch (error) {
      nativeDictationActive = false;
      setAvatarState("idle");
      micButton.textContent = "🎙";
      messageBox.textContent = "কথা শোনা শুরু করা যায়নি।";
      maybeResumeWakeListening();
    }
  }
};

function submitNativeDictation() {
  nativeDictationActive = false;
  nativeListening = false;

  const finalText = nativeDictationChunks.join(" ").trim();
  nativeDictationChunks = [];

  micButton.textContent = "🎙";

  if (finalText) {
    setAvatarState("processing");
    messageBox.textContent = "তোমার পুরো কথাটি Jannat-কে পাঠাচ্ছি…";
    sendToJannat(finalText);
  } else {
    setAvatarState("idle");
    messageBox.textContent = "কোনো কথা শনাক্ত হয়নি। আবার চেষ্টা করো।";
    maybeResumeWakeListening();
  }
}

window.JannatVoiceCallbacks = {
  onStatus(status) {
    setAvatarState(status === "hearing" ? "listening" : status);
    if (status === "listening" || status === "hearing") {
      if (typeof noteUserActivity === "function") noteUserActivity();
      nativeListening = true;
      micButton.textContent = "🔴";
      messageBox.textContent = "বলতে থাকো, আমি শুনছি… / Speak now, I'm listening…";
    } else if (status === "processing") {
      nativeListening = false;
      micButton.textContent = nativeDictationActive ? "🔴" : "🎙";
      messageBox.textContent = nativeDictationActive
        ? "কথার অংশটি বুঝছি, তুমি বলতে থাকো…"
        : "তোমার কথা বুঝতে চেষ্টা করছি… / Processing your speech…";
    }
    else if (status === "idle") {
      nativeListening = false;
      micButton.textContent = "🎙";
    }
  },

  onUtteranceDone() {
    if (!nativeSpeechQueue.length) return;
    nativeSpeechQueueIndex++;
    speakNextNativeSegment(nativeSpeechQueueSequence);
  },

  onUtteranceError() {
    if (!nativeSpeechQueue.length) return;
    cancelNativeSpeechQueue();
    setAvatarState("idle");
    messageBox.textContent = "ভয়েসের একটি অংশ চালানো যায়নি।";
  },

  onDictationChunk(text) {
    if (text && text.trim()) {
      nativeDictationChunks.push(text.trim());
    }
  },

  onDictationFinished() {
    submitNativeDictation();
  },

  onResult(text) {
    nativeDictationActive = false;
    nativeListening = false;
    setAvatarState("processing");
    micButton.textContent = "🎙";
    if (text && text.trim()) sendToJannat(text.trim());
  },

  onError(error) {
    cancelNativeSpeechQueue();
    nativeListening = false;

    // Preserve already-recognized chunks if the speech service fails later.
    if (nativeDictationChunks.length) {
      submitNativeDictation();
      return;
    }

    nativeDictationActive = false;
    setAvatarState("idle");
    micButton.textContent = "🎙";
    const messages = {
      recognition_unavailable: "এই ফোনে Speech Recognition সুবিধা পাওয়া যায়নি।",
      microphone_permission_denied: "মাইক্রোফোন ব্যবহারের অনুমতি প্রয়োজন।",
      no_speech_result: "কোনো কথা শনাক্ত হয়নি। আবার চেষ্টা করো।",
      tts_language_unavailable: "এই ভাষার ভয়েস ফোনে পাওয়া যাচ্ছে না।"
    };
    messageBox.textContent = messages[error] ||
      ("ভয়েসে সমস্যা: " + error);
    maybeResumeWakeListening();
  }
};

if (window.JannatNativeVoice) {
  micButton.addEventListener("click", () => {
    if (busy) return;

    cancelNativeSpeechQueue();

    if (nativeDictationActive) {
      messageBox.textContent = "শেষ কথাটি নিচ্ছি…";
      window.JannatNativeVoice.stopListening();
      return;
    }

    if (wakeListeningEnabled && window.JannatWakeControl) {
      window.JannatWakeControl.pauseWakeForDictation();
    }
    nativeDictationChunks = [];
    nativeDictationActive = true;

    try {
      window.JannatNativeVoice.startListening();
    } catch (error) {
      nativeDictationActive = false;
      nativeListening = false;
      setAvatarState("idle");
      micButton.textContent = "🎙";
      messageBox.textContent = "মাইক্রোফোন চালু করা যায়নি।";
    }
  });
  if (wakeToggleButton && window.JannatWakeControl) {
    updateWakeToggle(window.JannatWakeControl.isWakeListeningEnabled());
    wakeToggleButton.addEventListener("click", () => {
      if (wakeListeningEnabled) {
        window.JannatWakeControl.stopWakeListening();
        updateWakeToggle(false);
      } else {
        messageBox.textContent = "Wake Listening-এর অনুমতি যাচাই করছি…";
        window.JannatWakeControl.startWakeListening();
      }
    });
  }
} else if (SpeechRecognition) {
  const recognition = new SpeechRecognition();
  recognition.continuous = false;
  recognition.interimResults = false;
  recognition.maxAlternatives = 1;
  let browserSpeechReceived = false;
  let browserListening = false;

  recognition.onstart = () => {
    browserListening = true;
    browserSpeechReceived = false;
    if (typeof noteUserActivity === "function") noteUserActivity();
    setAvatarState("listening");
    micButton.textContent = "🔴";
    messageBox.textContent = "বলতে থাকো, আমি শুনছি… / Speak now, I'm listening…";
  };

  recognition.onresult = event => {
    browserSpeechReceived = true;
    setAvatarState("processing");
    const spokenText = event.results[0][0].transcript;
    sendToJannat(spokenText);
  };

  recognition.onerror = event => {
    browserListening = false;
    setAvatarState("idle");
    messageBox.textContent = "মাইক্রোফোনে সমস্যা: " + event.error;
  };

  recognition.onend = () => {
    browserListening = false;
    if (!browserSpeechReceived) setAvatarState("idle");
    micButton.textContent = "🎙";
  };

  micButton.addEventListener("click", () => {
    if (busy) return;

    if (browserListening) {
      recognition.stop();
      browserListening = false;
      setAvatarState("idle");
      micButton.textContent = "🎙";
      return;
    }

    try {
      browserSpeakSequence++;
      cancelNativeSpeechQueue();
      if ("speechSynthesis" in window) speechSynthesis.cancel();
      recognition.start();
    } catch (error) {
      setAvatarState("idle");
      messageBox.textContent = "একটু অপেক্ষা করে আবার চাপ দাও।";
    }
  });
} else {
  micButton.addEventListener("click", () => {
    messageBox.textContent = "এই ডিভাইসে ভয়েস সুবিধা পাওয়া যাচ্ছে না।";
  });
}

// JANNAT FIRST-RUN SETUP
const setupPanel = document.getElementById("setup-panel");
const setupResult = document.getElementById("setup-result");
const allOptionsMenu = document.getElementById("all-options");
const setupToggleButton = document.getElementById("setup-toggle");
const memorySavingToggle = document.getElementById("memory-saving-enabled");
const memoryRefreshButton = document.getElementById("memory-refresh");
const memoryList = document.getElementById("memory-list");
const memoryDeleteAllButton = document.getElementById("memory-delete-all");
let memoryLoaded = false;

async function loadMemorySettings() {
  try {
    const response = await fetch("/api/memory-settings");
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || "Memory সেটিং লোড হয়নি।");
    memorySavingToggle.checked = data.memory_saving_enabled !== false;
  } catch (error) {
    memoryList.textContent = error.message;
  }
}

async function loadSavedMemories() {
  memoryList.textContent = "Saved Memory লোড হচ্ছে...";
  try {
    const response = await fetch("/api/memories");
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || "Saved Memory লোড করা যায়নি।");
    memoryList.replaceChildren();

    if (!Array.isArray(data.memories) || data.memories.length === 0) {
      memoryList.textContent = "কোনো Saved Memory নেই।";
      memoryLoaded = true;
      return;
    }

    data.memories.forEach((item) => {
      const entry = document.createElement("div");
      entry.className = "memory-entry";
      const content = document.createElement("div");
      content.textContent = item.memory || "";
      const removeButton = document.createElement("button");
      removeButton.type = "button";
      removeButton.textContent = "এই Memory মুছো";
      removeButton.addEventListener("click", async () => {
        if (!confirm("এই Saved Memory-টি মুছে ফেলবে? Chat History অক্ষত থাকবে।")) return;
        removeButton.disabled = true;
        try {
          const result = await fetch("/api/memories/" + encodeURIComponent(item.id), {method:"DELETE"});
          const resultData = await result.json();
          if (!result.ok) throw new Error(resultData.error || "Memory মুছতে পারিনি।");
          await loadSavedMemories();
        } catch (error) {
          removeButton.disabled = false;
          alert(error.message);
        }
      });
      entry.append(content, removeButton);
      memoryList.appendChild(entry);
    });
    memoryLoaded = true;
  } catch (error) {
    memoryList.textContent = error.message;
    memoryLoaded = false;
  }
}

memorySavingToggle.addEventListener("change", async () => {
  const requestedValue = memorySavingToggle.checked;
  memorySavingToggle.disabled = true;
  try {
    const response = await fetch("/api/memory-settings", {
      method:"POST",
      headers:{"Content-Type":"application/json"},
      body:JSON.stringify({memory_saving_enabled:requestedValue})
    });
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || "সেটিং সংরক্ষণ হয়নি।");
    memoryList.textContent = requestedValue
      ? "নতুন Memory সংরক্ষণ চালু হয়েছে।"
      : "নতুন Memory সংরক্ষণ বন্ধ হয়েছে। আগের Memory অক্ষত আছে।";
  } catch (error) {
    memorySavingToggle.checked = !requestedValue;
    memoryList.textContent = error.message;
  } finally {
    memorySavingToggle.disabled = false;
  }
});

memoryRefreshButton.addEventListener("click", loadSavedMemories);

memoryDeleteAllButton.addEventListener("click", async () => {
  if (!confirm("সব Saved Memory মুছে ফেলবে? Chat History মুছবে না। এই কাজ ফিরিয়ে আনা যাবে না।")) return;
  memoryDeleteAllButton.disabled = true;
  try {
    const response = await fetch("/api/memories", {method:"DELETE"});
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || "সব Memory মুছতে পারিনি।");
    await loadSavedMemories();
    memoryList.textContent = "সব Saved Memory মুছে ফেলা হয়েছে। Chat History অক্ষত আছে।";
  } catch (error) {
    memoryList.textContent = error.message;
  } finally {
    memoryDeleteAllButton.disabled = false;
  }
});

if (setupToggleButton) {
  setupToggleButton.addEventListener("click", () => {
    const isHidden = getComputedStyle(setupPanel).display === "none";
    setupPanel.style.display = isHidden ? "block" : "none";
    if (isHidden) {
      loadMemorySettings();
      if (!memoryLoaded) loadSavedMemories();
    }
  });
}

// JANNAT PROACTIVE CHECK-IN: foreground and idle only
const checkinEnabled = document.getElementById("checkin-enabled");
const checkinPauseButton = document.getElementById("checkin-pause");
const checkinStatus = document.getElementById("checkin-status");
let lastUserActivity = Date.now();
let pendingCheckinQuestion = null;

const checkinPrompts = [
  "আজকের দিনটা এখন পর্যন্ত কেমন যাচ্ছে?",
  "আজ কোথাও গিয়েছিলে? দিনটা কেমন কাটল?",
  "এই মুহূর্তে কী নিয়ে ব্যস্ত আছো?",
  "আজ এমন কী ঘটেছে, যেটা তোমার মনে থাকবে?",
  "আজ নতুন কিছু শিখেছ বা দেখেছ?",
  "কোনো কাজে কি আমার সাহায্য দরকার?",
  "আজকের সবচেয়ে ভালো লাগার মুহূর্ত কোনটা ছিল?",
  "এখন কী নিয়ে ভাবছ?"
];

function checkinToday() {
  const date = new Date();
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

function updateCheckinControls() {
  if (!checkinEnabled || !checkinPauseButton || !checkinStatus) return;
  let paused = false;
  try {
    paused = localStorage.getItem("jannat_checkin_paused") === checkinToday();
  } catch (_) {}
  checkinPauseButton.textContent = paused
    ? "আজকের Pause তুলে নাও"
    : "আজকের জন্য Pause";
  checkinStatus.textContent = !checkinEnabled.checked
    ? "Proactive Check-in বন্ধ আছে।"
    : paused
      ? "আজকের জন্য Check-in Pause করা আছে।"
      : "চালু আছে। তুমি অবসর থাকলে Jannat স্বাভাবিকভাবে কথা শুরু করতে পারে।";
}

if (checkinEnabled && checkinPauseButton && checkinStatus) {
  try {
    checkinEnabled.checked =
      localStorage.getItem("jannat_checkin_enabled") !== "false";
  } catch (_) {}

  checkinEnabled.addEventListener("change", () => {
    try {
      localStorage.setItem(
        "jannat_checkin_enabled",
        String(checkinEnabled.checked)
      );
    } catch (_) {}
    updateCheckinControls();
  });

  checkinPauseButton.addEventListener("click", () => {
    try {
      if (localStorage.getItem("jannat_checkin_paused") === checkinToday()) {
        localStorage.removeItem("jannat_checkin_paused");
      } else {
        localStorage.setItem("jannat_checkin_paused", checkinToday());
      }
    } catch (_) {}
    updateCheckinControls();
  });

  updateCheckinControls();
}

function noteUserActivity() {
  lastUserActivity = Date.now();
}

document.addEventListener("pointerdown", noteUserActivity, { passive: true });
document.addEventListener("keydown", noteUserActivity);
document.addEventListener("visibilitychange", () => {
  if (!document.hidden) {
    noteUserActivity();
    refreshNotificationAccessStatus();
  }
});

function maybeStartCheckin() {
  if (!checkinEnabled || !checkinEnabled.checked) return;
  if (!checkinPauseButton || !checkinStatus) return;
  if (document.hidden || document.visibilityState !== "visible") return;
  if (busy || nativeListening || currentAvatarState !== "idle") return;
  if (Date.now() - lastUserActivity < 5 * 60 * 1000) return;

  const active = document.activeElement;
  if (active && ["INPUT", "TEXTAREA"].includes(active.tagName)) return;

  const today = checkinToday();
  let paused = false;
  let count = 0;
  let lastTime = 0;
  let lastDay = "";
  let lastPrompt = -1;

  try {
    paused = localStorage.getItem("jannat_checkin_paused") === today;
    count = Number(localStorage.getItem("jannat_checkin_count") || 0);
    lastDay = localStorage.getItem("jannat_checkin_day") || "";
    lastTime = Number(localStorage.getItem("jannat_checkin_last_time") || 0);
    lastPrompt = Number(localStorage.getItem("jannat_checkin_last_prompt") || -1);
  } catch (_) {}

  if (paused) return;
  if (lastDay !== today) count = 0;
  if (count >= 2) return;
  if (lastTime && Date.now() - lastTime < 4 * 60 * 60 * 1000) return;

  const choices = checkinPrompts
    .map((_, index) => index)
    .filter(index => index !== lastPrompt);
  const promptIndex = choices[Math.floor(Math.random() * choices.length)];
  const question = checkinPrompts[promptIndex];

  pendingCheckinQuestion = { text: question, time: Date.now() };
  addMessage(question, "jannat");
  messageBox.textContent = "জান্নাত তোমার খোঁজ নিচ্ছে…";
  speak(question, "caring");

  try {
    localStorage.setItem("jannat_checkin_day", today);
    localStorage.setItem("jannat_checkin_count", String(count + 1));
    localStorage.setItem("jannat_checkin_last_time", String(Date.now()));
    localStorage.setItem("jannat_checkin_last_prompt", String(promptIndex));
  } catch (_) {}

  lastUserActivity = Date.now();
}

setInterval(maybeStartCheckin, 30000);

async function checkSetup() {
  try {
    const response = await fetch("/api/status");
    const status = await response.json();

    const setupComplete = status.gemini_configured && status.firebase_configured;
    setupPanel.style.display = setupComplete ? "none" : "block";
    if (status.firebase_configured) {
      loadMemorySettings();
      if (!memoryLoaded) loadSavedMemories();
    }
    if (!setupComplete && allOptionsMenu) allOptionsMenu.open = true;
  } catch (error) {
    setupPanel.style.display = "block";
    if (allOptionsMenu) allOptionsMenu.open = true;
    setupResult.textContent = "সার্ভারের সঙ্গে সংযোগ হচ্ছে না।";
  }
}

document.getElementById("save-gemini").addEventListener("click", async () => {
  const key = document.getElementById("gemini-key").value.trim();
  setupResult.textContent = "Gemini Key সংরক্ষণ হচ্ছে...";

  try {
    const response = await fetch("/api/setup/gemini", {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify({api_key: key})
    });
    const data = await response.json();

    if (!response.ok) throw new Error(data.error || "সংরক্ষণ করা যায়নি।");

    document.getElementById("gemini-key").value = "";
    setupResult.textContent = "Gemini Key সংরক্ষিত হয়েছে।";
    checkSetup();
  } catch (error) {
    setupResult.textContent = error.message;
  }
});

document.getElementById("firebase-login").addEventListener("click", async () => {
  const apiKey = document.getElementById("firebase-key").value.trim();
  const email = document.getElementById("firebase-email").value.trim();
  const password = document.getElementById("firebase-password").value;

  setupResult.textContent = "Firebase Login হচ্ছে...";

  try {
    const response = await fetch("/api/setup/firebase", {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify({
        api_key: apiKey,
        email: email,
        password: password
      })
    });
    const data = await response.json();

    if (!response.ok) throw new Error(data.error || "Login সফল হয়নি।");

    document.getElementById("firebase-password").value = "";
    setupResult.textContent = "Firebase Login সফল হয়েছে।";
    checkSetup();
    loadSavedMemories();
  } catch (error) {
    setupResult.textContent = error.message;
  }
});

checkSetup();
