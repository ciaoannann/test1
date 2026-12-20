// 朗讀回答，並在播完時通知，讓麥克風不會把自己的聲音當成使用者講話。

const CHARS_PER_SECOND = 4;
const TAIL_MS = 400;

function estimateMs(text) {
  return Math.max(1200, Math.round((String(text).length / CHARS_PER_SECOND) * 1000)) + TAIL_MS;
}

function sleep(ms, token) {
  return new Promise((resolve) => {
    const timer = setTimeout(resolve, ms);
    token.cancel = () => {
      clearTimeout(timer);
      resolve();
    };
  });
}

export function createSpeaker() {
  let current = null;

  function stop() {
    const playing = current;
    current = null;
    if (!playing) return;
    if (playing.token.cancel) playing.token.cancel();
    if (playing.resolveEnded) playing.resolveEnded();
    try { if (playing.player) playing.player.stop(); } catch (_) {}
    try { if (playing.player) playing.player.destroy(); } catch (_) {}
    try { if (playing.task && playing.task.state === 'running') playing.task.abort(); } catch (_) {}
  }

  // 播完（或被 stop() 中斷）才 resolve。朗讀失敗不丟錯，只是直接結束。
  async function speak(text) {
    stop();
    const content = String(text || '').trim();
    if (!content || typeof speechSynthesis === 'undefined' || typeof SpeechSynthesisUtterance === 'undefined') {
      return;
    }
    const playing = { token: {}, player: null, task: null, resolveEnded: null };
    current = playing;
    const utterance = new SpeechSynthesisUtterance(content);
    const fallbackMs = estimateMs(content);

    try {
      if (typeof speechSynthesis.synthesize === 'function' && typeof SpeechAudioPlayer !== 'undefined') {
        const task = await speechSynthesis.synthesize(utterance);
        if (current !== playing) {
          try { task.abort(); } catch (_) {}
          return;
        }
        playing.task = task;
        const player = new SpeechAudioPlayer(task);
        playing.player = player;
        const ended = new Promise((resolve) => {
          playing.resolveEnded = resolve;
          const audio = player.audioPlayer;
          if (audio && typeof audio.onEnded === 'function') audio.onEnded(resolve);
          if (audio && typeof audio.onError === 'function') audio.onError(resolve);
        });
        player.play();
        // 保險：沒收到播完事件時，用估計長度的兩倍當上限。
        await Promise.race([ended, sleep(fallbackMs * 2 + 3000, playing.token)]);
        if (current === playing) await sleep(TAIL_MS, playing.token);
      } else {
        speechSynthesis.speak(utterance, 'immediate');
        await sleep(fallbackMs, playing.token);
      }
    } catch (error) {
      console.error('[glasstalk] tts failed', error && error.message);
    } finally {
      if (current === playing) stop();
    }
  }

  return { speak, stop, isSpeaking: () => Boolean(current) };
}
