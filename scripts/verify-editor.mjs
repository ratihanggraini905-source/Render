import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('app/src/main/assets/index.html', 'utf8');
const mainActivity = fs.readFileSync('app/src/main/java/com/example/MainActivity.kt', 'utf8');
const nativeEncoder = fs.readFileSync('app/src/main/java/com/example/NativeEncoderCapabilities.kt', 'utf8');
const nativeVideoEncoder = fs.readFileSync('app/src/main/java/com/example/NativeVideoEncoder.kt', 'utf8');
const nativeAudioTranscoder = fs.readFileSync('app/src/main/java/com/example/NativeAudioTranscoder.kt', 'utf8');
const nativeRenderTest = fs.readFileSync('app/src/androidTest/java/com/example/NativeRenderPipelineInstrumentedTest.kt', 'utf8');
const ids = [...html.matchAll(/\bid=["']([^"']+)["']/g)].map(m => m[1]);
const duplicates = ids.filter((id, i) => ids.indexOf(id) !== i);
assert.deepEqual([...new Set(duplicates)], [], 'HTML must not contain duplicate IDs');

const idSet = new Set(ids);
for (const match of html.matchAll(/getElementById\(['"]([^'"]+)['"]\)/g)) {
  assert.ok(idSet.has(match[1]), `Missing DOM element: ${match[1]}`);
}
const scripts = [...html.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/gi)].map(m => m[1]).filter(x => x.trim());
assert.ok(scripts.length, 'Expected inline application script');
for (const [index, source] of scripts.entries()) {
  new vm.Script(source, { filename: `index-inline-${index}.js` });
}

const required = [
  'function drawVisualizer(', 'function drawVisualizerOverlay(', 'function drawFrame(', 'async function startWebRender(',
  "const mode=state.viz.mode||'bars'", "const anim = layer.anim || 'none'",
  'renderResolution', 'renderFps', 'renderAspect', 'renderVideoQuality',
  'renderAudioQuality', 'renderBitrateSlider', 'const restore =',
  'function syncVideoLayers(', 'const playbackPreviewFrameDue = state.isPlaying && (now - lastPlaybackPreviewFrameAt >= 33)', 'if (playbackPreviewFrameDue) {', 'syncVideoLayers(state.currentTime, true);', 'syncVideoLayers(state.currentTime, false)',
  'function waitForRenderMediaReady(', 'async function seekTimelineVideos(',
  'waitForNativeCallback(\'submitNativeFrame\'', 'waitForNativeCallback(\'finishNativeRender\'',
  'async function sampleTimelineAudio(projectTime, samplePlaybackRate = 1)', 'audioEngine.offlineFreqData = null',
  'const audioSampleEvery = Math.max(1, Math.ceil(fps / 15))', 'state.viz.enabled && i % audioSampleEvery === 0',
  'const samplePlaybackRate = Math.min(8, Math.max(1, audioSampleEvery / fps * 60))',
  'actualFps = ((i + 1) / elapsed).toFixed(1)',
  'projectTime = state.currentTime',
  'item.duration = v.duration',
  'btnImportVideo', 'btnImportImage', 'btnImportAudio', 'btnToggleMic',
  'btnAddText', 'btnUndo', 'btnRedo', 'btnStartRender', 'btnCancelRender',
  'function probeNativeEncoder(', 'window.onNativeEncoderCapabilities', 'nativeEncoderStatus',
  'getNativeEncoderCapabilities'
];
for (const token of required) assert.ok(html.includes(token), `Missing feature contract: ${token}`);
assert.ok(mainActivity.includes('NativeEncoderCapabilities.inspect(this@MainActivity)'), 'Missing Android bridge call to NativeEncoderCapabilities.inspect(context)');
assert.ok(nativeEncoder.includes('object NativeEncoderCapabilities') && nativeEncoder.includes('fun inspect(context: Context): JSONObject'), 'Missing native encoder capability implementation');
assert.ok(nativeEncoder.includes('COLOR_FormatSurface'), 'Native encoder probe must verify Surface input support');
assert.ok(nativeVideoEncoder.includes('MediaCodecList(MediaCodecList.REGULAR_CODECS)') && nativeVideoEncoder.includes('MediaCodec.createByCodecName'), 'Native video encoder must enumerate and initialize compatible AVC MediaCodec encoders');
assert.ok(nativeVideoEncoder.includes('createInputSurface()'), 'Native video encoder must use the codec input Surface');
assert.ok(nativeVideoEncoder.includes('eglPresentationTimeANDROID'), 'Native video encoder must set deterministic EGL frame timestamps');
assert.ok(nativeVideoEncoder.includes('MediaMuxer'), 'Native video encoder must mux MP4 output');
assert.ok(nativeVideoEncoder.includes('signalEndOfInputStream()'), 'Native video encoder must signal end of stream');
assert.ok(nativeVideoEncoder.includes('BUFFER_FLAG_CODEC_CONFIG'), 'Native video encoder must exclude codec config buffers from MP4 samples');
assert.ok(nativeVideoEncoder.includes('audioExtractor') && nativeVideoEncoder.includes('writeAudioSamples()'), 'Native MP4 must include the AAC audio track');
assert.ok(nativeAudioTranscoder.includes('MediaCodec.createDecoderByType') && nativeAudioTranscoder.includes('MediaCodec.createEncoderByType'), 'Imported audio must be decoded and transcoded to AAC');
assert.ok(nativeAudioTranscoder.includes('drainAacOutput()'), 'AAC encoder output must be drained while feeding PCM');
assert.ok(nativeAudioTranscoder.includes('bitrate.coerceIn') && nativeAudioTranscoder.includes('gain'), 'Native AAC export must apply selected quality and audio volume');
assert.ok(nativeAudioTranscoder.includes('MIMETYPE_AUDIO_RAW') && nativeAudioTranscoder.includes('transcodeRawPcmToAac'), 'WAV/raw PCM sources must be supported without an audio decoder');
assert.ok(nativeRenderTest.includes('rawPcmAudioIsConvertedToAac'), 'Emulator must verify WAV/raw PCM audio conversion');
assert.ok(mainActivity.includes('audioBitrateKbps') && mainActivity.includes('audioGain') && mainActivity.includes('codecName'), 'Android bridge must receive audio quality, volume and selected codec');
assert.ok(html.includes('audioBitrateKbps, audioGain') && html.includes('(codecCaps && codecCaps.name)'), 'Editor must pass audio settings and selected codec to Android');
assert.ok(nativeVideoEncoder.includes('createByCodecName'), 'Native renderer must use the selected encoder codec');
assert.ok(nativeRenderTest.includes('nativeTimelineVideoAndTranscodedAudioProducePlayableMp4Tracks'), 'An end-to-end native MP4 emulator test is required');
assert.ok(nativeRenderTest.includes('MIMETYPE_VIDEO_AVC') && nativeRenderTest.includes('MIMETYPE_AUDIO_AAC'), 'Emulator test must verify both AVC and AAC tracks');
assert.ok(mainActivity.includes('fun submitNativeFrame(') && mainActivity.includes('fun finishNativeRender('), 'Android bridge must accept timeline frames and finalize native MP4');
assert.ok(html.includes('window.onNativeFrameComplete') && html.includes('waitForNativeCallback(\'startNativeRender\''), 'Editor must wait for native frame pipeline callbacks');
assert.ok(!html.includes('new MediaRecorder(') && !html.includes('canvas.captureStream('), 'Legacy WebView MediaRecorder export must be removed');
assert.ok(!mainActivity.includes('fun saveRenderedVideo(') && !mainActivity.includes('saveVideoToGallery(videoBytes'), 'Legacy base64 MP4 save bridge must be removed');
assert.ok(!html.includes('<option value="h265">'), 'Unsupported H.265 option must not be offered');
assert.ok(html.includes('function presetIconMarkup(index)') && html.includes('String(index + 1).padStart(2, \'0\')'), 'RGB preset choices must use lightweight numeric labels');
assert.ok(html.includes('PRESET ${i + 1}') && html.includes('text-lg font-bold'), 'RGB preset choices must display readable numeric labels');
assert.ok(html.includes('#presetGrid {') && html.includes('max-height: 240px;'), 'RGB preset list must have an independently bounded scroll area');
assert.ok(html.includes('overflow-y: auto;') && html.includes('overscroll-behavior-y: contain;'), 'RGB preset scrolling must stay inside its own panel');
assert.ok(html.includes('touch-action: pan-y;'), 'RGB preset list must accept vertical touch scrolling');
assert.ok(html.includes('.viz-overlay-pick svg rect'), 'Overlay visualizer thumbnails must animate vertically');
assert.ok(html.includes('performance.now()*.001'), 'Idle visualizer animation must use a live clock');
assert.ok(html.includes('liveAudioFrameDue', 'playbackPreviewFrameDue', 'idleVisualizerFrameDue') && html.includes('now - lastIdleVisualizerFrameAt >= 66'), 'Enabled visualizer must repaint while the editor is idle at a throttled frame rate');
assert.ok(html.includes('const data=hasActiveAudio?audioEngine.getFreq():null'), 'Idle visualizer must use animated fallback values without active audio');
assert.ok(html.includes('height: 100%;') && html.includes('overflow: hidden;'), 'Editor shell must stay inside the viewport instead of moving as one long page');
assert.ok(html.includes('flex: 0 0 clamp(230px, 38dvh, 420px);'), 'Editor preview must retain a stable viewport slot');
assert.ok(html.includes('flex: 1 1 0%;') && html.includes('min-height: 0;') && html.includes('height: auto;'), 'Active tool panel must own the remaining scrollable height');
assert.ok(html.includes('grid.scrollTop = previousScrollTop;'), 'Selecting a preset must preserve the preset-list scroll position');

const presetModesMatch = html.match(/const presetModes = \[(.*?)\];/s);
assert.ok(presetModesMatch, 'Expected the 40 RGB preset mode list');
const presetModes = [...presetModesMatch[1].matchAll(/'([^']+)'/g)].map(match => match[1]);
assert.equal(presetModes.length, 40, 'RGB Visualizer must expose 40 presets');
assert.equal(new Set(presetModes).size, 40, 'All 40 RGB presets must map to distinct modes');
assert.equal([...html.matchAll(/class="viz-overlay-pick/g)].length, 4, 'Overlay Visualizer must expose exactly four preview choices');
for (const label of ['Radial', 'RGB Bars', 'LED Grid', 'Dot Matrix']) {
  assert.ok(html.includes('>' + label + '</span>'), 'Missing overlay preview: ' + label);
}
console.log(`PASS: ${scripts.length} inline script(s), ${ids.length} unique DOM IDs, DOM references and tool contracts.`);
