#include <gtk/gtk.h>

#include <alsa/asoundlib.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>

#include "../defines.h"
#include "../util.h"
#include "audio.h"

#include "../generated_headers/android_media_AudioTrack.h"

JNIEXPORT void JNICALL Java_android_media_AudioTrack_native_1constructor(JNIEnv *env, jobject this, jint streamType, jint rate, jint channel_config, jint audioFormat, jint buffer_size, jint mode)
{

	snd_pcm_t *pcm_handle;
	snd_pcm_hw_params_t *params;

	unsigned int channels;
	unsigned int channels_out;
	unsigned int period_time;
	unsigned int buffer_time;

	int ret;

	/* Open the PCM device in playback mode */
	ret = snd_pcm_open(&pcm_handle, PCM_DEVICE, SND_PCM_STREAM_PLAYBACK, 0);
	if (ret < 0) {
		/* tl_audiotrack: no output device: the Java side reports STATE_UNINITIALIZED */
		printf("ERROR: Can't open \"%s\" PCM device. %s\n", PCM_DEVICE, snd_strerror(ret));
		_SET_LONG_FIELD(this, "pcm_handle", 0);
		return;
	}

	snd_pcm_hw_params_alloca(&params);
	helper_hw_params_init(pcm_handle, params, rate, channel_config, SND_PCM_FORMAT_S16_LE, &channels);

	/*--↓*/
	snd_pcm_uframes_t buffer_size_as_uframes_t = buffer_size / channels / 2; // 2 means PCM16
	snd_pcm_hw_params_set_buffer_size_near(pcm_handle, params, &buffer_size_as_uframes_t);
	/*--↑*/

	/* set the period time to 1/4 of the buffer time */
	ret = snd_pcm_hw_params_get_buffer_time(params, &buffer_time, NULL);
	period_time = buffer_time / 4;
	ret = snd_pcm_hw_params_set_period_time_near(pcm_handle, params, &period_time, NULL);

	/* Write parameters */
	ret = snd_pcm_hw_params(pcm_handle, params);
	if (ret < 0)
		printf("ERROR: Can't set harware parameters. %s\n", snd_strerror(ret));

	//snd_pcm_hw_params_free (hw_params);

	/*--↓*/
	snd_pcm_uframes_t period_size;

	ret = snd_pcm_hw_params_get_period_size(params, &period_size, 0);
	if (ret < 0)
		printf("Error calling snd_pcm_hw_params_get_period_size: %s\n", snd_strerror(ret));

	snd_pcm_sw_params_t *sw_params;

	snd_pcm_sw_params_malloc(&sw_params);
	snd_pcm_sw_params_current(pcm_handle, sw_params);

	snd_pcm_sw_params_set_start_threshold(pcm_handle, sw_params, (buffer_size_as_uframes_t / period_size) * period_size);
	snd_pcm_sw_params_set_avail_min(pcm_handle, sw_params, period_size);

	snd_pcm_sw_params(pcm_handle, sw_params);

	//snd_pcm_sw_params_free (sw_params);
	/*--↑*/

	/* Resume information */
	printf("PCM name: '%s'\n", snd_pcm_name(pcm_handle));

	printf("PCM state: %s\n", snd_pcm_state_name(snd_pcm_state(pcm_handle)));

	snd_pcm_hw_params_get_channels(params, &channels_out);
	printf("channels: %i ", channels_out);

	if (channels_out == 1)
		printf("(mono)\n");
	else if (channels_out == 2)
		printf("(stereo)\n");

	unsigned int tmp;
	snd_pcm_hw_params_get_rate(params, &tmp, 0);
	printf("rate: %d bps\n", tmp);

	snd_pcm_hw_params_get_period_time(params, &period_time, NULL);

	_SET_LONG_FIELD(this, "pcm_handle", _INTPTR(pcm_handle));
	snd_pcm_uframes_t buffer_frames = 0;
	snd_pcm_hw_params_get_buffer_size(params, &buffer_frames);
	_SET_INT_FIELD(this, "buffer_frames", (jint)buffer_frames);
	_SET_LONG_FIELD(this, "params", _INTPTR(params));
	_SET_INT_FIELD(this, "channels", channels_out);
	_SET_INT_FIELD(this, "period_time", period_time);
}

JNIEXPORT jint JNICALL Java_android_media_AudioTrack_getMinBufferSize(JNIEnv *env, jclass this_class, jint sampleRateInHz, jint channelConfig, jint audioFormat)
{
	snd_pcm_t *pcm_handle;
	snd_pcm_hw_params_t *params;
	snd_pcm_uframes_t frames;
	int ret;
	unsigned int num_channels;

	ret = snd_pcm_open(&pcm_handle, PCM_DEVICE, SND_PCM_STREAM_PLAYBACK, 0);
	if (ret < 0)
	{
		printf("Error calling snd_pcm_open: %s\n", snd_strerror(ret));
		return -1; /* AOSP: ERROR when the output cannot be queried */
	}

	snd_pcm_hw_params_alloca(&params);
	helper_hw_params_init(pcm_handle, params, sampleRateInHz, channelConfig, SND_PCM_FORMAT_S16_LE, &num_channels); // FIXME: a switch?

	ret = snd_pcm_hw_params(pcm_handle, params);
	if (ret < 0)
		printf("Error calling snd_pcm_hw_params: %s\n", snd_strerror(ret));

	ret = snd_pcm_hw_params_get_period_size(params, &frames, 0);
	if (ret < 0)
		printf("Error calling snd_pcm_hw_params_get_period_size: %s\n", snd_strerror(ret));

	// TODO: snd_pcm_hw_params_free(params) causes segfault, is it not supposed to be called?
	snd_pcm_close(pcm_handle);

	/* tl_audiotrack: the period size is returned, not kept in a static field */

	printf("\n\nJava_android_media_AudioTrack_getMinBufferSize is returning: %ld\n\n\n", frames * num_channels * 2);
	return frames * num_channels * 2; // FIXME: 2 bytes = 16 bits (s16)
}

struct jni_callback_data {
	JavaVM *jvm;
	jobject this;
	jclass this_class;
	jobject listener;
	jint period_time;
};
void periodic_update_callback(snd_async_handler_t *pcm_callback)
{
	struct jni_callback_data *d = snd_async_handler_get_callback_private(pcm_callback);
	int getenv_ret;
	int attach_ret = -1;

	//	printf("periodic_update_callback called!\n");

	JNIEnv *env;
	getenv_ret = (*d->jvm)->GetEnv(d->jvm, (void **)&env, JNI_VERSION_1_6);

	//printf("!!!! GetEnv: %p getenv_ret: %d\n",env, getenv_ret);
	if (getenv_ret == JNI_EDETACHED) {
		printf("!!!! JNI_EDETACHED\n");
		attach_ret = (*d->jvm)->AttachCurrentThread(d->jvm, (void **)&env, NULL);
		// TODO error checking
	}

	if (d->listener)
		J__AudioTrack__OnPlaybackPositionUpdateListener__onPeriodicNotification(env, d->listener, d->this);

	if ((*env)->ExceptionCheck(env))
		(*env)->ExceptionDescribe(env);

	if (attach_ret == JNI_OK) // if we (succesfully) attached a thread, we should probably detach it now
		(*d->jvm)->DetachCurrentThread(d->jvm);

	// microseconds to milliseconds
	//g_timeout_add (d->period_time / 1000 - 2, G_SOURCE_FUNC(helper_loop), d);
	//return G_SOURCE_REMOVE;
}

JNIEXPORT void JNICALL Java_android_media_AudioTrack_native_1play(JNIEnv *env, jobject this)
{
	jint period_time = _GET_INT_FIELD(this, "period_time");

	// FIXME - this callback should probably be set up elsewhere

	JavaVM *jvm;
	(*env)->GetJavaVM(env, &jvm);

	struct jni_callback_data *callback_data = malloc(sizeof(struct jni_callback_data));
	callback_data->jvm = jvm;
	callback_data->this = _REF(this);
	callback_data->this_class = _REF(_CLASS(this));
	callback_data->listener = _REF(_GET_OBJ_FIELD(this, "periodic_update_listener", "Landroid/media/AudioTrack$OnPlaybackPositionUpdateListener;"));
	callback_data->period_time = period_time;

	// microseconds to milliseconds
	//g_timeout_add (period_time / 1000, G_SOURCE_FUNC(helper_loop), callback_data);

	/*--↓*/
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));

	snd_async_handler_t *pcm_callback;

	snd_async_add_pcm_handler(&pcm_callback, pcm_handle, periodic_update_callback, callback_data);
	/*--↑*/

	/* tl_audiotrack: start from whatever state the last stop()/pause()/underrun left. A stream
	 * still playing out what was queued before stop() (RUNNING) just goes on, as AudioFlinger keeps
	 * mixing a stopped track's remaining frames when it is started again. */
	switch (snd_pcm_state(pcm_handle)) {
		case SND_PCM_STATE_PAUSED:
			snd_pcm_pause(pcm_handle, FALSE);
			break;
		case SND_PCM_STATE_RUNNING:
		case SND_PCM_STATE_DRAINING:
			break;
		case SND_PCM_STATE_PREPARED:
			snd_pcm_start(pcm_handle);
			break;
		default: /* SETUP, XRUN (the queue played out after stop(), or an underrun), SUSPENDED */
			snd_pcm_prepare(pcm_handle);
			snd_pcm_start(pcm_handle);
			break;
	}
}

static int tl_xruns; /* tl_audiotrack: underruns since the last read (per process; tracks read and clear it) */

static int write_frames(snd_pcm_t *pcm_handle, const void *buffer, int frames_to_write, float volume)
{
	if (volume != 1.f) {
		for (int i = 0; i < frames_to_write * 2; i++)
			((jshort *)(buffer))[i] *= volume;
	}
	snd_pcm_sframes_t frames_written = snd_pcm_writei(pcm_handle, buffer, frames_to_write);
	if (frames_written == -EPIPE) {
		tl_xruns++;
		snd_pcm_recover(pcm_handle, frames_written, 0);
		frames_written = snd_pcm_writei(pcm_handle, buffer, frames_to_write);
		snd_pcm_start(pcm_handle);
	}
	if (frames_written < 0) {
		printf("ERROR. Can't write to PCM device. %s\n", snd_strerror(frames_written));
		frames_written = 0;
	}
	return frames_written;
}

JNIEXPORT jint JNICALL Java_android_media_AudioTrack_native_1write___3BIIF(JNIEnv *env, jobject this, jbyteArray audio_data, jint offset_in_bytes, jint frames_to_write, jfloat volume)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));

	jbyte *buffer = _GET_BYTE_ARRAY_ELEMENTS(audio_data);
	snd_pcm_sframes_t frames_written = write_frames(pcm_handle, buffer + offset_in_bytes, frames_to_write, volume);
	_RELEASE_BYTE_ARRAY_ELEMENTS(audio_data, buffer);

	return frames_written;
}

JNIEXPORT jint JNICALL Java_android_media_AudioTrack_native_1write___3SIIF(JNIEnv *env, jobject this, jshortArray audio_data, jint offset_in_shorts, jint frames_to_write, jfloat volume)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));

	jshort *buffer = (*env)->GetShortArrayElements(env, audio_data, NULL);
	snd_pcm_sframes_t frames_written = write_frames(pcm_handle, buffer + offset_in_shorts, frames_to_write, volume);
	(*env)->ReleaseShortArrayElements(env, audio_data, buffer, 0);

	return frames_written;
}

JNIEXPORT void JNICALL Java_android_media_AudioTrack_native_1pause(JNIEnv *env, jobject this)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));
	snd_pcm_pause(pcm_handle, TRUE);
}

JNIEXPORT void JNICALL Java_android_media_AudioTrack_native_1release(JNIEnv *env, jobject this)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));
	snd_pcm_close(pcm_handle);
}

JNIEXPORT jint JNICALL Java_android_media_AudioTrack_native_1getPlaybackHeadPosition(JNIEnv *env, jobject this)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));
	snd_pcm_sframes_t delay = 0;
	/* tl_audiotrack: frames written but not yet presented. snd_pcm_delay fails once the stream
	 * underran (XRUN): then everything written has been presented, and the delay is 0 (it used
	 * to return an uninitialized value, which made the head position jump around). */
	if (!pcm_handle || snd_pcm_delay(pcm_handle, &delay) < 0 || delay < 0)
		delay = 0;

	return delay;
}

/* ---- teslalinux additions (tl_audiotrack) ---- */

/* AOSP: "When used on an instance created in MODE_STREAM mode, audio will stop playing after the
 * last buffer that was written has been played." AudioFlinger keeps mixing a stopped track until
 * its queued frames run out, so a playing stream is left to play out what it holds (ExoPlayer
 * calls stop() as soon as it has written the end of a clip, with up to a whole buffer still
 * queued: dropping it cut every voice prompt short). Then the stream underruns, which the next
 * play() or write() recovers from. A paused track is not active in AudioFlinger: stop() resets it,
 * and its queued frames are discarded. */
JNIEXPORT void JNICALL Java_android_media_AudioTrack_native_1stop(JNIEnv *env, jobject this)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));
	if (!pcm_handle)
		return;
	snd_pcm_state_t state = snd_pcm_state(pcm_handle);
	if (state == SND_PCM_STATE_RUNNING || state == SND_PCM_STATE_DRAINING)
		return;
	snd_pcm_drop(pcm_handle);
	snd_pcm_prepare(pcm_handle);
}

/* Before data is written to a stopped track: AOSP holds frames written after stop() until the next
 * start(), behind the ones still being played out. ALSA cannot hold new frames back on a running
 * stream, so the play-out is finished first (at most one buffer's duration; blocking) and the
 * stream prepared again; frames written from then on wait for play(). Returns 0 when the stream
 * is ready, or -EAGAIN for a non-blocking write while it still plays out (nothing written). */
JNIEXPORT jint JNICALL Java_android_media_AudioTrack_native_1finishPlayout(JNIEnv *env, jobject this, jboolean blocking)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));
	if (!pcm_handle)
		return 0;
	snd_pcm_state_t state = snd_pcm_state(pcm_handle);
	if (state == SND_PCM_STATE_RUNNING || state == SND_PCM_STATE_DRAINING) {
		if (!blocking)
			return -EAGAIN;
		snd_pcm_drain(pcm_handle);
		state = snd_pcm_state(pcm_handle);
	}
	if (state != SND_PCM_STATE_PREPARED)
		snd_pcm_prepare(pcm_handle);
	return 0;
}

JNIEXPORT void JNICALL Java_android_media_AudioTrack_native_1flush(JNIEnv *env, jobject this)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));
	if (!pcm_handle)
		return;
	snd_pcm_drop(pcm_handle);
	snd_pcm_prepare(pcm_handle);
}

/* frames that can be written without blocking (the free part of the ALSA ring buffer) */
JNIEXPORT jint JNICALL Java_android_media_AudioTrack_native_1avail(JNIEnv *env, jobject this)
{
	snd_pcm_t *pcm_handle = _PTR(_GET_LONG_FIELD(this, "pcm_handle"));
	if (!pcm_handle)
		return 0;
	snd_pcm_sframes_t avail = snd_pcm_avail_update(pcm_handle);
	if (avail < 0) {
		snd_pcm_recover(pcm_handle, avail, 1);
		avail = snd_pcm_avail_update(pcm_handle);
	}
	return avail < 0 ? 0 : (jint)avail;
}

JNIEXPORT jint JNICALL Java_android_media_AudioTrack_native_1takeUnderruns(JNIEnv *env, jobject this)
{
	int n = tl_xruns;
	tl_xruns = 0;
	return n;
}
