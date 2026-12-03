// JANNAT AI - Gemini Voice Chat

const micButton = document.querySelector(".mic");
const messageBox = document.querySelector(".message");

let busy = false;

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

function speak(text, emotion = "neutral") {
  const cleanText = String(text || "")
    .replace(/\p{Extended_Pictographic}/gu, "")
    .trim();

  if (!cleanText) return;

  const isBangla = /[\u0980-\u09FF]/.test(cleanText);
  const languageTag = isBangla ? "bn-BD" : "en-US";

  const voiceStyles = {
    happy:      { rate: 0.88, pitch: 1.16 },
    playful:    { rate: 0.90, pitch: 1.18 },
    concerned:  { rate: 0.80, pitch: 1.08 },
    frustrated: { rate: 0.82, pitch: 1.08 },
    neutral:    { rate: 0.84, pitch: 1.12 }
  };

  const style = voiceStyles[emotion] || voiceStyles.neutral;

  if (window.JannatNativeVoice) {
    window.JannatNativeVoice.speak(
      cleanText,
      languageTag,
      style.rate,
      style.pitch
    );
    return;
  }

  if (!("speechSynthesis" in window)) return;

  speechSynthesis.cancel();

  const utterance = new SpeechSynthesisUtterance(cleanText);
  utterance.lang = languageTag;
  utterance.rate = style.rate;
  utterance.pitch = style.pitch;

  const selectVoice = () => {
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

async function sendToJannat(text) {
  if (busy || !text.trim()) return;

  busy = true;
  addMessage(text, "me");
  messageBox.textContent = "জান্নাত তোমার কথা শুনেছে, উত্তর তৈরি করছে…";

  const waiting = addMessage("একটু অপেক্ষা করো…", "jannat");

  try {
    const response = await fetch("/api/chat", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ message: text })
    });

    const data = await response.json();

    if (!response.ok) {
      throw new Error(data.error || "সার্ভারে সমস্যা হয়েছে।");
    }

    waiting.textContent = "জান্নাত: " + data.answer;
    messageBox.textContent = "জান্নাত তোমাকে উত্তর দিয়েছে ❤️";
    speak(data.answer, data.emotion);

  } catch (error) {
    waiting.textContent = "সমস্যা: " + error.message;
    messageBox.textContent = "আবার চেষ্টা করো।";
  } finally {
    busy = false;
  }
}

const SpeechRecognition =
  window.SpeechRecognition || window.webkitSpeechRecognition;

const languageOptions = document.querySelectorAll(".language-option");
let selectedLanguage = "bn-BD";

languageOptions.forEach(option => {
  option.addEventListener("click", () => {
    selectedLanguage = option.dataset.lang;

    languageOptions.forEach(item => {
      item.classList.toggle("active", item === option);
    });

    messageBox.textContent =
      selectedLanguage === "bn-BD"
        ? "বাংলা ভাষা নির্বাচিত হয়েছে।"
        : "English language selected.";
  });
});

let nativeListening = false;

window.JannatVoiceCallbacks = {
  onStatus(status) {
    if (status === "listening" || status === "hearing") {
      nativeListening = true;
      micButton.textContent = "🔴";
      messageBox.textContent =
        selectedLanguage === "bn-BD"
          ? "বলতে থাকো, আমি শুনছি…"
          : "Speak now, I'm listening…";
    } else if (status === "processing") {
      nativeListening = false;
      micButton.textContent = "🎙";
      messageBox.textContent =
        selectedLanguage === "bn-BD"
          ? "তোমার কথা বুঝতে চেষ্টা করছি…"
          : "Processing your speech…";
    }
  },

  onResult(text) {
    nativeListening = false;
    micButton.textContent = "🎙";
    if (text && text.trim()) sendToJannat(text.trim());
  },

  onError(error) {
    nativeListening = false;
    micButton.textContent = "🎙";
    const messages = {
      recognition_unavailable: "এই ফোনে Speech Recognition সুবিধা পাওয়া যায়নি।",
      microphone_permission_denied: "মাইক্রোফোন ব্যবহারের অনুমতি প্রয়োজন।",
      no_speech_result: "কোনো কথা শনাক্ত হয়নি। আবার চেষ্টা করো।",
      tts_language_unavailable: "এই ভাষার ভয়েস ফোনে পাওয়া যাচ্ছে না।"
    };
    messageBox.textContent = messages[error] ||
      ("ভয়েসে সমস্যা: " + error);
  }
};

if (window.JannatNativeVoice) {
  micButton.addEventListener("click", () => {
    if (busy) return;

    if (nativeListening) {
      window.JannatNativeVoice.stopListening();
      nativeListening = false;
      micButton.textContent = "🎙";
      return;
    }

    try {
      window.JannatNativeVoice.startListening(selectedLanguage);
    } catch (error) {
      messageBox.textContent = "মাইক্রোফোন চালু করা যায়নি।";
    }
  });
} else if (SpeechRecognition) {
  const recognition = new SpeechRecognition();
  recognition.continuous = false;
  recognition.interimResults = false;
  recognition.maxAlternatives = 1;

  recognition.onstart = () => {
    micButton.textContent = "🔴";
    messageBox.textContent =
      selectedLanguage === "bn-BD"
        ? "বলতে থাকো, আমি শুনছি…"
        : "Speak now, I'm listening…";
  };

  recognition.onresult = event => {
    const spokenText = event.results[0][0].transcript;
    sendToJannat(spokenText);
  };

  recognition.onerror = event => {
    messageBox.textContent = "মাইক্রোফোনে সমস্যা: " + event.error;
  };

  recognition.onend = () => {
    micButton.textContent = "🎙";
  };

  micButton.addEventListener("click", () => {
    if (busy) return;
    try {
      recognition.lang = selectedLanguage;
      recognition.start();
    } catch (error) {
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

async function checkSetup() {
  try {
    const response = await fetch("/api/status");
    const status = await response.json();

    setupPanel.style.display =
      status.gemini_configured && status.firebase_configured
        ? "none" : "block";
  } catch (error) {
    setupPanel.style.display = "block";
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
  } catch (error) {
    setupResult.textContent = error.message;
  }
});

checkSetup();
