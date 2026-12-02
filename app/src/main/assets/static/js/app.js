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

function speak(text, emotion = 'neutral') {
  if (!("speechSynthesis" in window)) return;

  const cleanText = text
    .replace(/\p{Extended_Pictographic}/gu, "")
    .trim();

  if (!cleanText) return;

  speechSynthesis.cancel();

  const isBangla = /[\u0980-\u09FF]/.test(cleanText);
  const language = isBangla ? "bn" : "en";
  const languageTag = isBangla ? "bn-BD" : "en-US";

  const voiceText = new SpeechSynthesisUtterance(cleanText);
  voiceText.lang = languageTag;
  const voiceStyles = {
    happy:      { rate: 0.88, pitch: 1.16 },
    playful:    { rate: 0.90, pitch: 1.18 },
    concerned:  { rate: 0.80, pitch: 1.08 },
    frustrated: { rate: 0.82, pitch: 1.08 },
    neutral:    { rate: 0.84, pitch: 1.12 }
  };

  const style = voiceStyles[emotion] || voiceStyles.neutral;
  voiceText.rate = style.rate;
  voiceText.pitch = style.pitch;

  function selectVoice() {
    const voices = speechSynthesis.getVoices();
    const matchingVoices = voices.filter(v =>
      v.lang && v.lang.toLowerCase().startsWith(language)
    );

    const femaleVoice = matchingVoices.find(v =>
      /(female|woman|zira|samantha|susan|karen|victoria|aria|jenny)/i.test(v.name)
    );

    const selectedVoice =
      femaleVoice ||
      matchingVoices.find(v => v.default) ||
      matchingVoices[0];

    if (selectedVoice) {
      voiceText.voice = selectedVoice;
      voiceText.lang = selectedVoice.lang || languageTag;
    }

    speechSynthesis.speak(voiceText);
  }

  if (speechSynthesis.getVoices().length) {
    selectVoice();
  } else {
    speechSynthesis.addEventListener(
      "voiceschanged",
      function onVoicesChanged() {
        speechSynthesis.removeEventListener(
          "voiceschanged",
          onVoicesChanged
        );
        selectVoice();
      },
      { once: true }
    );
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

if (SpeechRecognition) {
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
    messageBox.textContent =
      "মাইক্রোফোনে সমস্যা: " + event.error;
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
    messageBox.textContent =
      "এই ব্রাউজারে ভয়েস সুবিধা নেই। Chrome ব্যবহার করো।";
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
