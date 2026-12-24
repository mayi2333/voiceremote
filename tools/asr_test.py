import time, wave, numpy as np, sherpa_onnx
m='tools/sherpa/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17'
rec=sherpa_onnx.OfflineRecognizer.from_sense_voice(model=m+'/model.int8.onnx',tokens=m+'/tokens.txt',num_threads=4,language='zh',use_itn=True,debug=False)
def run(path):
    w=wave.open(path); sr=w.getframerate(); n=w.getnframes()
    a=np.frombuffer(w.readframes(n),dtype=np.int16).astype(np.float32)/32768.0
    t0=time.time(); s=rec.create_stream(); s.accept_waveform(sr,a); rec.decode_stream(s)
    dt=time.time()-t0
    return s.result.text, n/sr, dt
for f in ('zh.wav','yue.wav'):
    txt,dur,dt=run(m+'/test_wavs/'+f)
    print('%s dur=%.2fs asr=%.2fs rtf=%.3f => %s'%(f,dur,dt,dt/dur,txt))
