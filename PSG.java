import javax.sound.sampled.*;
import java.io.*;

public final class PSG {
	int regs0, regs1, regs2, regs3;                 // channel data
	int vol0, vol1, vol2, vol3;                     // channel volume (level: 0 = mute, 15 = max)
	int polarity0, polarity1, polarity2, polarity3; // output polarity of each channel (1 or -1)
	int counter0, counter1, counter2, counter3;     // clock counter for each channel
	int noise_sr = 0x8000;                          // noise generator shift register (16-bit LFSR)
	int nbit = 0;                                   // noise counter output bit (LFSR shifts on its 0->1 edge)
	int[] noise_freq = {0x10, 0x20, 0x40};          // noise counter reset values for the three fixed shift rates
	int clock = 3579545 / 16;                       // clock frequency (NTSC only)
	int tick  = (clock / 60) / 735;                 // how many ticks in a frame
	int current;                                    // currently latched channel

	// PSG writes are recorded as (z80 cycle, value) events and applied in time order by output()
	// Fast write streams (1-bit PCM speech in After Burner) need this.
	public int frameCycles = 0;                        // z80 cycles elapsed in the current frame
	int[] eventCycles = new int[4096];
	int[] eventValue = new int[4096];
	int numEvents = 0;

	AudioFormat format;
	SourceDataLine line;
	DataLine.Info info;
    byte[] buffer; // buffer of sound for each frame
    int sampleRate = 44100; // 44.1 KHz for sampling rate
    int bufferLength = 735; // Length is sampleRate / Frames_per_second (60 for NTSC)
    int bufsiz;
    public java.io.OutputStream recOut = null; // DIAG: record generated audio buffers to a file
	public boolean enabled, chan0, chan1, chan2, chan3; // Enabled/disabled flags for sound and channels
	
	public PSG() {
		enabled = true; // enable sound ...
		chan0 = true; chan1 = true; chan2 = true; chan3 = true; // ... and all channels

		// Set up audio data line for output to speakers
		format = new AudioFormat(sampleRate, 8, 1, true, false);
		info = new DataLine.Info(SourceDataLine.class, format);
		if (!AudioSystem.isLineSupported(info)) {
			enabled = false;
			System.out.println("PSG ERROR: Audio format not supported, sound is DISABLED");
		}
		else {
			try {
				line = (SourceDataLine)AudioSystem.getLine(info);
				line.open(format, Math.max(16384, sampleRate / 2)); // about 500 ms requested
				buffer = new byte[bufferLength];
				bufsiz = line.getBufferSize();
				line.start();
			} catch(LineUnavailableException e) { enabled = false; System.out.println("PSG: ERROR - no available audio line"); }
		}

		reset();
	}
	
	public void reset() {
		polarity0 = 1; polarity1 = 1; polarity2 = 1; polarity3 = 1;
		vol0 = 0; vol1 = 0; vol2 = 0; vol3 = 0;
		regs0 = 0; regs1 = 0; regs2 = 0; regs3 = 0;
		noise_sr = 0x8000;
		nbit = 0;
		numEvents = 0;
		frameCycles = 0;
	}

	public void toggleEnabled() {
		enabled = !enabled;
	}

	public void saveState(DataOutputStream out) throws IOException {
		out.writeShort(regs0); out.writeShort(regs1); out.writeShort(regs2); out.writeShort(regs3);
		out.writeByte(vol0);   out.writeByte(vol1);   out.writeByte(vol2);   out.writeByte(vol3);
		out.writeByte(polarity0); out.writeByte(polarity1); out.writeByte(polarity2); out.writeByte(polarity3);
		out.writeInt(counter0); out.writeInt(counter1); out.writeInt(counter2); out.writeInt(counter3);
		out.writeInt(noise_sr);
		out.writeByte(current);
	}

	public void loadState(DataInputStream in) throws IOException {
		regs0 = in.readUnsignedShort(); regs1 = in.readUnsignedShort();
		regs2 = in.readUnsignedShort(); regs3 = in.readUnsignedShort();

		vol0 = in.readUnsignedByte(); vol1 = in.readUnsignedByte();
		vol2 = in.readUnsignedByte(); vol3 = in.readUnsignedByte();

		// polarity is 1 or -1: read back as a signed byte.
		polarity0 = in.readByte(); polarity1 = in.readByte();
		polarity2 = in.readByte(); polarity3 = in.readByte();

		counter0 = in.readInt(); counter1 = in.readInt();
		counter2 = in.readInt(); counter3 = in.readInt();

		noise_sr = in.readInt();
		current = in.readUnsignedByte();
		nbit = 0;   // not part of the save format; noise phase restarts here
	}
	
	public void clearEvents() { // drop pending writes of a frameskipped frame
		numEvents = 0;
	}
	
	/* public final void write(int value)
	 *   Handles data write to PSG ports at address $7F and mirrored at $7E.
	 *   The write is queued as an event and applied by output() at the exact
	 *   cycle it happened, so write bursts inside a frame are not lost.
	 */
	public final void write(int value) {
		if(!enabled && recOut == null) return;
		
		if(numEvents == eventCycles.length) { // grow the event queue if a frame is heavier than expected
			int[] cyc = new int[eventCycles.length * 2];
			int[] val = new int[eventValue.length * 2];
			System.arraycopy(eventCycles, 0, cyc, 0, numEvents);
			System.arraycopy(eventValue, 0, val, 0, numEvents);
			eventCycles = cyc; eventValue = val;
		}
		eventCycles[numEvents] = frameCycles; eventValue[numEvents] = value; numEvents++;
	}
	
	/* private final void apply(int value)
	 *   Decodes one PSG write into the register state.
	 */
	private final void apply(int value) {
		if((value & 0x80) != 0) {
			current = (value >> 4) & 0x7;
			switch(current) {
				case 0:    // channel 0 data
					regs0 &= ~0xF;
					regs0 = value & 0xF;
					break;
				case 1:    // channel 0 volume
					vol0 = ~value & 0xF;
					break;
				case 2:    // channel 1 data
					regs1 &= ~0xF;
					regs1 = value & 0xF;
					break;
				case 3:    // channel 1 volume
					vol1 = ~value & 0xF;
					break;
				case 4:    // channel 2 data
					regs2 &= ~0xF;
					regs2 = value & 0xF;
					break;
				case 5:    // channel 2 volume
					vol2 = ~value & 0xF;
					break;
				case 6:    // noise data
					regs3 = value & 0x7;
					noise_sr = 0x8000;
					break;
				case 7:    // noise volume
					vol3 = ~value & 0xF;
					break;
			}
		}
		else {
			switch(current) {
				case 0:    // channel 0 data
					regs0 &= 0xF;
					regs0 |= (value & 0x3F) << 4;
					break;
				case 1:    // channel 0 volume
					vol0 = ~value & 0xF;
					break;
				case 2:    // channel 1 data
					regs1 &= 0xF;
					regs1 |= (value & 0x3F) << 4;
					break;
				case 3:    // channel 1 volume
					vol1 = ~value & 0xF;
					break;
				case 4:    // channel 2 data
					regs2 &= 0xF;
					regs2 |= (value & 0x3F) << 4;
					break;
				case 5:    // channel 2 volume
					vol2 = ~value & 0xF;
					break;
				case 6:    // noise data
					regs3 = value & 0x7;
					noise_sr = 0x8000;
					break;
				case 7:    // noise volume
					vol3 = ~value & 0xF;
					break;
			}
		}
	}
	
	/* public final void output()
	 *   Outputs audio data to speakers. The PSG state is stepped one PSG
	 *   clock at a time (16 z80 cycles) across the whole frame, applying
	 *   queued writes at their exact cycle and emitting one 44.1 kHz sample
	 *   every ~5.08 PSG clocks.
	 */
	public final void output() {
		if(!enabled && recOut == null) return;
		
		int psgClocks = (262 * 228) / 16;   // PSG clocks in a full frame (3733)
		int ev = 0;                         // next unapplied write event
		int sample = 0;                     // next audio sample to fill
		int sum;
		
		for(int k = 0; k <= psgClocks; k++) {
			int cyc = k << 4;               // z80 cycle this PSG clock falls in
			while(ev < numEvents && eventCycles[ev] <= cyc) { apply(eventValue[ev]); ev++; }
			
			// channels 0-2 - square wave generators. A register value of 0 or
			// 1 holds the output at +1 (DC) instead of toggling: that is how
			// the chip plays 1-bit PCM, modulating the volume per sample.
			if(chan0) {
				int p = regs0 & 0x3FF;
				if(p > 1) {
					counter0 -= 1;
					if(counter0 <= 0) { counter0 += p; polarity0 = -polarity0; }
				}
				else polarity0 = 1;
			}
			
			if(chan1) {
				int p = regs1 & 0x3FF;
				if(p > 1) {
					counter1 -= 1;
					if(counter1 <= 0) { counter1 += p; polarity1 = -polarity1; }
				}
				else polarity1 = 1;
			}
			
			if(chan2) {
				int p = regs2 & 0x3FF;
				if(p > 1) {
					counter2 -= 1;
					if(counter2 <= 0) { counter2 += p; polarity2 = -polarity2; }
				}
				else polarity2 = 1;
			}
			
			// channel 3 - periodic/white noise generator. The LFSR shifts only
			// on the 0->1 edge of the noise counter output bit, i.e. once every
			// two counter hits.
			if(chan3) {
				counter3 -= 1;
				if(counter3 <= 0) {
					counter3 += ((regs3 & 0x3) == 0x3) ? (regs2 & 0x3FF) << 1 : noise_freq[regs3 & 0x3] << 1;
					nbit ^= 1;
					if(nbit != 0) {
						int feedback = ((regs3 & 0x4) != 0) ? (noise_sr & 1) ^ ((noise_sr >> 3) & 1) : (noise_sr & 1);
						noise_sr = (noise_sr >> 1) | (feedback << 15);
						polarity3 = ((noise_sr & 1) == 1) ? 1 : -1;
					}
				}
			}
			
			while(sample < bufferLength && sample < ((k + 1) * bufferLength) / psgClocks) {
				sum = 0;
				if(chan0) sum += vol0 * polarity0;
				if(chan1) sum += vol1 * polarity1;
				if(chan2) sum += vol2 * polarity2;
				if(chan3) sum += vol3 * polarity3;
				buffer[sample++] = (byte) sum;
			}
		}
		
		while(sample < bufferLength) {   // leftover samples from the last clocks
			sum = 0;
			if(chan0) sum += vol0 * polarity0;
			if(chan1) sum += vol1 * polarity1;
			if(chan2) sum += vol2 * polarity2;
			if(chan3) sum += vol3 * polarity3;
			buffer[sample++] = (byte) sum;
		}
		
		if(recOut != null) {
			try { recOut.write(buffer); } catch(IOException e) {}
		}
		if(enabled) {
			try {
				line.write(buffer, 0, bufferLength); // output data to speakers
			} catch(RuntimeException e) {
				enabled = false;
				System.out.println("PSG ERROR: audio line failed, sound is disabled");
			}
		}
	}
}
