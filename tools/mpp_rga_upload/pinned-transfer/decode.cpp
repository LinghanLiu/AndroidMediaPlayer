#include <android/log.h>
#include <jni.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <climits>
#ifdef ENABLE_RGA_IMPORT
#include "im2d_buffer.h"
#include "im2d_common.h"
#include "im2d_single.h"
#include "rga.h"
#endif
#include <cinttypes>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <set>
#include <string>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>

extern "C" {
#include <libavformat/avformat.h>
#include <libavcodec/bsf.h>
#include <libavutil/error.h>
#include <rk_mpi.h>
#include <mpp_buffer.h>
#include <mpp_frame.h>
#include <mpp_packet.h>
}

#include "upload.h"

namespace {
constexpr const char *TAG="MPP23";
std::atomic<bool> cancelled{false};
std::atomic<int> test_rga{0};
using Clock=std::chrono::steady_clock;
using namespace std::chrono_literals;
constexpr unsigned MAX_FRAMES=1200, MAX_BUFFERS=24;
constexpr unsigned TEST_WIDTH=3840, TEST_HEIGHT=2160;
constexpr unsigned EXPECTED_TEST_FRAMES=720;
constexpr unsigned MAX_PACKET_BYTES=8u*1024u*1024u;
struct Probe {
    AVFormatContext *input=nullptr;
    AVBSFContext *bsf=nullptr;
    AVPacket *packet=nullptr, *au=nullptr;
    MppCtx ctx=nullptr;
    MppApi *mpi=nullptr;
    MppBufferGroup group=nullptr;
    int video=-1;
    AVRational tb{0,1};
    bool eos=false, configured=false, delivering=false;
    unsigned expected=0, submitted=0, good=0, errors=0, discards=0, fd_valid=0, dma_confirmed=0;
    unsigned transient_input=0, transient_output=0, rga_imported=0, rga_released=0;
    double rga_import_ms=0, scale_ms=0, scale_max_ms=0;
    unsigned scaled=0, samples=0;
    UploadProbe gpu;
    MppBufferGroup dst_group=nullptr;
    MppBuffer dst_buffer=nullptr;
#ifdef ENABLE_RGA_IMPORT
    rga_buffer_handle_t dst_handle=0;
#endif
    const int phase=test_rga.load(std::memory_order_relaxed);
    const bool import_requested=phase>=1;
    bool geometry_ok=true, all_linear=true;
    std::set<std::pair<dev_t,ino_t>> dma_ids;
    std::set<int64_t> output_pts;
    std::set<int64_t> submitted_pts;
    std::string issue;
    Clock::time_point start, first, last, progressed;
    ~Probe(){
#ifdef ENABLE_RGA_IMPORT
        if(dst_handle)releasebuffer_handle(dst_handle);
#endif
        if(dst_buffer)mpp_buffer_put(dst_buffer);
        if(dst_group)mpp_buffer_group_put(dst_group);
        // Internal input and output buffers are not retained beyond context teardown.
        if(ctx){if(mpi && delivering) mpi->reset(ctx); mpp_destroy(ctx);}
        if(group) mpp_buffer_group_put(group);
        av_packet_free(&au); av_packet_free(&packet);
        av_bsf_free(&bsf); avformat_close_input(&input);
    }
    bool bad(const char *where,int status=0){
        issue=std::string(where)+" ("+std::to_string(status)+")";
        __android_log_print(ANDROID_LOG_ERROR,TAG,"failure stage=%s status=%d",where,status);
        return false;
    }
    bool expired() const {
        auto now=Clock::now();
        return cancelled.load(std::memory_order_relaxed)||now-progressed>8s||now-start>90s;
    }
    bool open(const char *path) {
        AVDictionary *opts=nullptr;
        av_dict_set(&opts,"protocol_whitelist","file",0);
        int ret=avformat_open_input(&input,path,av_find_input_format("mov"),&opts);
        av_dict_free(&opts);
        if(ret<0)return bad("mov_header",ret);
        // The MOV index contains the codec parameters: no avformat_find_stream_info()
        // and no software decoder context is created.
        for(unsigned i=0;i<input->nb_streams;i++)
            if(input->streams[i]->codecpar->codec_type==AVMEDIA_TYPE_VIDEO){
                if(video>=0)return bad("multiple_video_tracks");
                video=static_cast<int>(i);
            }
        if(video<0)return bad("video_track");
        auto *stream=input->streams[video]; auto *par=stream->codecpar;tb=stream->time_base;
        const bool hevc=par->codec_id==AV_CODEC_ID_HEVC;
        if(!hevc && par->codec_id!=AV_CODEC_ID_H264)return bad("unsupported_stream_codec",par->codec_id);
        AVRational fps=stream->avg_frame_rate;
        if(par->width!=TEST_WIDTH || par->height!=TEST_HEIGHT || fps.den<=0 ||
           static_cast<int64_t>(fps.num)!=60LL*fps.den || stream->nb_frames!=EXPECTED_TEST_FRAMES ||
           tb.num<=0 || tb.den<=0)
            return bad("expected_fixed_4k60_720_frame_clip");
        expected=static_cast<unsigned>(stream->nb_frames);
        const AVBitStreamFilter *filter=av_bsf_get_by_name(hevc?"hevc_mp4toannexb":"h264_mp4toannexb");
        if(!filter)return bad("annexb_filter_missing");
        if((ret=av_bsf_alloc(filter,&bsf))<0)return bad("bsf_alloc",ret);
        if((ret=avcodec_parameters_copy(bsf->par_in,par))<0)return bad("bsf_param",ret);
        bsf->time_base_in=tb;
        if((ret=av_bsf_init(bsf))<0)return bad("bsf_init",ret);
        packet=av_packet_alloc();au=av_packet_alloc();
        if(!packet||!au)return bad("packet_alloc");
        MppCodingType type=hevc?MPP_VIDEO_CodingHEVC:MPP_VIDEO_CodingAVC;
        if((ret=mpp_check_support_format(MPP_CTX_DEC,type))!=MPP_OK)return bad("mpp_check_format",ret);
        if((ret=mpp_create(&ctx,&mpi))!=MPP_OK || !ctx || !mpi)return bad("mpp_create",ret);
        RK_U32 split=0; // MOV + BSF provide complete access units, not arbitrary byte slices.
        if((ret=mpi->control(ctx,MPP_DEC_SET_PARSER_SPLIT_MODE,&split))!=MPP_OK)return bad("mpp_packet_mode",ret);
        if((ret=mpp_init(ctx,MPP_CTX_DEC,type))!=MPP_OK)return bad("mpp_init_driver_or_codec",ret);
        delivering=true;
        RK_S64 timeout=0;
        if((ret=mpi->control(ctx,MPP_SET_INPUT_TIMEOUT,&timeout))!=MPP_OK)return bad("mpp_nonblock_input",ret);
        if((ret=mpi->control(ctx,MPP_SET_OUTPUT_TIMEOUT,&timeout))!=MPP_OK)return bad("mpp_nonblock_output",ret);
        MppFrameFormat linear=MPP_FMT_YUV420SP;
        if((ret=mpi->control(ctx,MPP_DEC_SET_OUTPUT_FORMAT,&linear))!=MPP_OK)return bad("mpp_request_linear_nv12",ret);
        __android_log_print(ANDROID_LOG_INFO,TAG,"source %s %dx%d %d/%d expected=%u %s; NV12 requested, actual checked per frame",
            avcodec_get_name(par->codec_id),par->width,par->height,fps.num,fps.den,expected,av_version_info());
        return true;
    }
#ifdef ENABLE_RGA_IMPORT
    bool scale(rga_buffer_handle_t src_handle,unsigned frame,int64_t pts,int hs,int vs) {
        constexpr int W=1920,H=1080,VS=1088;
        constexpr size_t N=W*VS*3/2;
        bool first_dst=!dst_handle;
        if(first_dst) {
            if(phase==4&&!gpu.open(W,H))return bad("egl_gles_upload_open");
            int rc=mpp_buffer_group_get_internal(&dst_group,MPP_BUFFER_TYPE_DMA_HEAP);
            if(rc!=MPP_OK||!dst_group)return bad("rga_dst_group",rc);
            rc=mpp_buffer_group_limit_config(dst_group,N,1);
            if(rc!=MPP_OK)return bad("rga_dst_group_limit",rc);
            rc=mpp_buffer_get(dst_group,&dst_buffer,N);
            if(rc!=MPP_OK||!dst_buffer)return bad("rga_dst_alloc",rc);
            const int fd=mpp_buffer_get_fd(dst_buffer);
            char p[64],target[64];
            snprintf(p,sizeof p,"/proc/self/fd/%d",fd);
            const ssize_t l=fd>=0?readlink(p,target,sizeof target-1):-1;
            if(l<0)return bad("rga_dst_fd",errno);
            target[l]=0;
            if(strncmp(target,"/dmabuf",7)&&strncmp(target,"anon_inode:dmabuf",17))return bad("rga_dst_not_dmabuf");
            dst_handle=importbuffer_fd(fd,static_cast<int>(N));
            if(!dst_handle)return bad("rga_dst_import",errno);
            __android_log_print(ANDROID_LOG_INFO,TAG,"rga_destination size=%dx%d stride=%dx%d bytes=%zu fd=%d link=%s",W,H,W,VS,N,fd,target);
        }
        auto src=wrapbuffer_handle_t(src_handle,3840,2160,hs,vs,RK_FORMAT_YCbCr_420_SP);
        auto dst=wrapbuffer_handle_t(dst_handle,W,H,W,VS,RK_FORMAT_YCbCr_420_SP);
        if(first_dst){
            const auto ck=imcheck_t(src,dst,{},{},{},{},0);
            if(ck!=IM_STATUS_SUCCESS&&ck!=IM_STATUS_NOERROR){__android_log_print(ANDROID_LOG_ERROR,TAG,"rga check %s",imStrError(ck));return bad("rga_imcheck",ck);}
        }
        auto start_scale=Clock::now();
        // Synchronous for first correctness check: input Frame and output buffer
        // stay owned until the blit has finished. No asynchronous GPU consumer.
        const auto rc=imresize(src,dst,0,0,IM_INTERP_DEFAULT,1,nullptr);
        const double ms=std::chrono::duration<double,std::milli>(Clock::now()-start_scale).count();
        if(rc!=IM_STATUS_SUCCESS){__android_log_print(ANDROID_LOG_ERROR,TAG,"rga resize %s",imStrError(rc));return bad("rga_imresize",rc);}
        scale_ms+=ms;scale_max_ms=std::max(scale_max_ms,ms);++scaled;
        const bool check=frame==1||frame==31||frame==181||frame==361||frame==541||frame==720;
        if(phase==4) {
            const auto t=Clock::now();
            int ret=mpp_buffer_sync_ro_begin(dst_buffer);
            if(ret!=MPP_OK)return bad("gpu_upload_sync_begin",ret);
            auto *data=static_cast<const unsigned char*>(mpp_buffer_get_ptr(dst_buffer));
            const bool ok=data&&gpu.draw(data,W,H,VS,check);
            ret=mpp_buffer_sync_ro_end(dst_buffer);
            if(ret!=MPP_OK||!ok)return bad("gpu_upload_or_pixel_check",ret);
            const double upload=std::chrono::duration<double,std::milli>(Clock::now()-t).count();
            gpu.sum_ms+=upload;gpu.max_ms=std::max(gpu.max_ms,upload);
            if(frame==expected)__android_log_print(ANDROID_LOG_INFO,TAG,"GPU_UPLOAD rendered=%u pixel_checks=%u upload_draw_sync_avg_ms=%.3f peak_ms=%.3f offscreen=1",gpu.rendered,gpu.pixels,gpu.sum_ms/gpu.rendered,gpu.max_ms);
        } else if(check) {
            int ret=mpp_buffer_sync_ro_begin(dst_buffer);
            if(ret!=MPP_OK)return bad("rga_validation_sync_begin",ret);
            auto *data=static_cast<const unsigned char*>(mpp_buffer_get_ptr(dst_buffer));
            if(!data){mpp_buffer_sync_ro_end(dst_buffer);return bad("rga_validation_map");}
            std::string y,u,v;
            auto append=[](std::string &s,unsigned char x){const char *h="0123456789abcdef";s+=h[x>>4];s+=h[x&15];};
            for(int row=0;row<8;row++)for(int col=0;col<12;col++) {
                int px=((2*col+1)*W/24)&~1,py=((2*row+1)*H/16)&~1;
                append(y,data[py*W+px]);
                int uv=W*VS+(py/2)*W+px;
                append(u,data[uv]);append(v,data[uv+1]);
            }
            ret=mpp_buffer_sync_ro_end(dst_buffer);
            if(ret!=MPP_OK)return bad("rga_validation_sync_end",ret);
            ++samples;
            __android_log_print(ANDROID_LOG_INFO,TAG,"RGA_SAMPLE frame=%u pts=%" PRId64 " y=%s u=%s v=%s",frame,pts,y.c_str(),u.c_str(),v.c_str());
        }
        return true;
    }
#endif
    bool describe(MppFrame f) {
        MppBuffer b=mpp_frame_get_buffer(f);
        if(!b){++errors;return true;}
        // FD returned by MPP is borrowed. No close(), dup(), CPU mmap or get_ptr().
        int fd=mpp_buffer_get_fd(b);
        struct stat st{};
        unsigned w=mpp_frame_get_width(f),h=mpp_frame_get_height(f);
        unsigned hs=mpp_frame_get_hor_stride(f),vs=mpp_frame_get_ver_stride(f);
        unsigned fmt=static_cast<unsigned>(mpp_frame_get_fmt(f));
        unsigned x=mpp_frame_get_offset_x(f),y=mpp_frame_get_offset_y(f);
        size_t bytes=mpp_buffer_get_size(b);
        size_t offset=mpp_buffer_get_offset(b);
        int64_t pts=mpp_frame_get_pts(f);
        if(w!=TEST_WIDTH||h!=TEST_HEIGHT||hs<w||vs<h||x>w||y>h)geometry_ok=false;
        if(fmt!=static_cast<unsigned>(MPP_FMT_YUV420SP)||x!=0||y!=0||offset!=0||
           (hs%2)||(vs%2)||bytes<static_cast<uint64_t>(hs)*vs*3/2)all_linear=false;
        bool open=fd>=0 && fcntl(fd,F_GETFD)>=0 && fstat(fd,&st)==0;
        bool identified=false;
        char target[128]="unavailable",name[64];
        if(open) {
            ++fd_valid;dma_ids.insert({st.st_dev,st.st_ino});
            snprintf(name,sizeof name,"/proc/self/fd/%d",fd);
            ssize_t n=readlink(name,target,sizeof target-1);
            if(n>=0){target[n]=0;
                identified=(!strncmp(target,"/dmabuf",7)||!strncmp(target,"anon_inode:dmabuf",17));
            } else snprintf(target,sizeof target,"unavailable");
            snprintf(name,sizeof name,"/proc/self/fdinfo/%d",fd);
            if(!identified)if(FILE *fp=fopen(name,"re")){
                char row[192];
                while(fgets(row,sizeof row,fp)) if(!strncmp(row,"exp_name:",9)){identified=true;break;}
                fclose(fp);
            }
        }
        if(identified)++dma_confirmed;
        if(import_requested) {
#ifdef ENABLE_RGA_IMPORT
            if(!open||!identified||!all_linear||!geometry_ok||bytes>INT_MAX)return bad("rga_unqualified_input");
            auto t=Clock::now();
            errno=0;
            rga_buffer_handle_t handle=importbuffer_fd(fd,static_cast<int>(bytes));
            int saved=errno;
            rga_import_ms+=std::chrono::duration<double,std::milli>(Clock::now()-t).count();
            if(!handle)return bad("rga_importbuffer_fd",saved);
            ++rga_imported;
            const bool resized=(phase!=2&&phase!=4)||scale(handle,good+1,pts,hs,vs);
            // Close only the RGA import handle. MPP still owns this borrowed fd.
            IM_STATUS status=releasebuffer_handle(handle);
            if(status!=IM_STATUS_SUCCESS&&status!=IM_STATUS_NOERROR)return bad("rga_releasebuffer_handle",status);
            ++rga_released;
            if(!resized)return false;
#else
            return bad("rga_not_compiled");
#endif
        }
        if(pts!=AV_NOPTS_VALUE) output_pts.insert(pts);
        last=Clock::now();
        if(!good)first=last;
        ++good;
        // Metadata only: this log does not expose or map decoded pixels.
        __android_log_print(ANDROID_LOG_INFO,TAG,
          "frame=%u pts_us=%" PRId64 " size=%ux%u stride=%ux%u crop_offset=%u,%u fmt=0x%x bytes=%zu buffer_offset=%zu fd=%d fd_open=%d dma_buf_confirmed=%d link=%s",
          good,pts,w,h,hs,vs,x,y,fmt,bytes,offset,fd,open,identified,target);
        return good<=MAX_FRAMES || bad("excess_frames");
    }
    bool drain(bool &did) {
        did=false;
        for(unsigned i=0;i<MAX_BUFFERS;i++) {
            MppFrame f=nullptr;int ret=mpi->decode_get_frame(ctx,&f);
            if(ret==MPP_ERR_TIMEOUT){++transient_output;return true;}
            if(ret!=MPP_OK){if(f)mpp_frame_deinit(&f);return bad("decode_get_frame",ret);}
            if(!f)return true;
            did=true;progressed=Clock::now();
            if(mpp_frame_get_info_change(f)) {
                const unsigned w=mpp_frame_get_width(f),h=mpp_frame_get_height(f);
                const size_t bytes=mpp_frame_get_buf_size(f);
                __android_log_print(ANDROID_LOG_INFO,TAG,"info change width=%u height=%u stride=%u/%u needed=%zu",
                    w,h,mpp_frame_get_hor_stride(f),mpp_frame_get_ver_stride(f),bytes);
                mpp_frame_deinit(&f);
                if(configured||w!=TEST_WIDTH||h!=TEST_HEIGHT||bytes==0||bytes>64u*1024u*1024u)
                    return bad("unsupported_info_change");
                ret=mpp_buffer_group_get_internal(&group,MPP_BUFFER_TYPE_DMA_HEAP);
                if(ret!=MPP_OK||!group)return bad("allocate_dma_heap_group",ret);
                if((ret=mpp_buffer_group_limit_config(group,bytes,MAX_BUFFERS))!=MPP_OK)return bad("limit_group",ret);
                if((ret=mpi->control(ctx,MPP_DEC_SET_EXT_BUF_GROUP,group))!=MPP_OK)return bad("register_group",ret);
                if((ret=mpi->control(ctx,MPP_DEC_SET_INFO_CHANGE_READY,nullptr))!=MPP_OK)return bad("ack_info_change",ret);
                configured=true;
                continue;
            }
            const bool terminal=mpp_frame_get_eos(f)!=0;
            if(mpp_frame_get_errinfo(f))++errors;
            else if(mpp_frame_get_discard(f))++discards;
            else if(mpp_frame_get_buffer(f)) {
                if(!describe(f)){mpp_frame_deinit(&f);return false;}
            } else if(!terminal)++errors;
            // No asynchronous consumer in Decode Only. Later RGA must hold this
            // frame (or an explicit MppBuffer reference) until its input is done.
            mpp_frame_deinit(&f);
            if(terminal){eos=true;return true;}
        }
        return true;
    }
    bool send(unsigned char *bytes, size_t len, int64_t pts, int64_t dts, bool final) {
        MppPacket p=nullptr;int ret=mpp_packet_init(&p,bytes,len);
        if(ret!=MPP_OK||!p)return bad("mpp_packet",ret);
        struct PacketGuard{MppPacket &p;~PacketGuard(){mpp_packet_deinit(&p);}} guard{p};
        if(final){
            if((ret=mpp_packet_set_eos(p))!=MPP_OK)return bad("set_eos",ret);
        } else {mpp_packet_set_pts(p,pts);mpp_packet_set_dts(p,dts);}
        auto deadline=Clock::now()+5s;
        while(true){
            if(cancelled.load(std::memory_order_relaxed))return bad("cancelled");
            if(expired() || Clock::now()>deadline)return bad("input_timeout");
            ret=mpi->decode_put_packet(ctx,p);
            if(ret==MPP_OK){if(!final){++submitted;if(pts!=AV_NOPTS_VALUE)submitted_pts.insert(pts);}
                progressed=Clock::now();break;}
            if(ret!=MPP_ERR_BUFFER_FULL&&ret!=MPP_ERR_TIMEOUT)return bad("decode_put_packet",ret);
            ++transient_input;
            bool did=false;if(!drain(did))return false;
            if(!did)std::this_thread::sleep_for(1ms);
        }
        bool did=false;return drain(did);
    }
    bool filtered() {
        while(true) {
            int ret=av_bsf_receive_packet(bsf,au);
            if(ret==AVERROR(EAGAIN)||ret==AVERROR_EOF)return true;
            if(ret<0)return bad("bsf_receive",ret);
            if(au->size<=0||static_cast<unsigned>(au->size)>MAX_PACKET_BYTES||submitted>=MAX_FRAMES)
                return bad("encoded_packet_limit");
            auto norm=[this](int64_t value){return value==AV_NOPTS_VALUE?value:av_rescale_q(value,bsf->time_base_out,AVRational{1,1000000});};
            if(!send(au->data,au->size,norm(au->pts),norm(au->dts),false))return false;
            av_packet_unref(au);
        }
    }
    bool run(){
        start=progressed=Clock::now();
        while(true){
            if(cancelled.load(std::memory_order_relaxed))return bad("cancelled");
            if(expired())return bad("run_timeout");
            int ret=av_read_frame(input,packet);
            if(ret==AVERROR_EOF)break;
            if(ret<0)return bad("mp4_read",ret);
            if(packet->stream_index==video){
                if(packet->size<=0||static_cast<unsigned>(packet->size)>MAX_PACKET_BYTES)return bad("demux_packet_limit");
                if((ret=av_bsf_send_packet(bsf,packet))<0)return bad("bsf_send",ret);
                if(!filtered())return false;
            } else av_packet_unref(packet);
        }
        int ret=av_bsf_send_packet(bsf,nullptr);
        if(ret<0)return bad("bsf_eos",ret);
        if(!filtered())return false;
        unsigned char dummy=0; if(!send(&dummy,0,0,0,true))return false;
        while(!eos){
            if(cancelled.load(std::memory_order_relaxed))return bad("cancelled");
            if(expired())return bad("output_eos_timeout");
            bool did=false;if(!drain(did))return false;
            if(!did)std::this_thread::sleep_for(1ms);
        }
        return true;
    }
    std::string result(bool ok) {
        const double seconds=start.time_since_epoch().count()?std::chrono::duration<double>(Clock::now()-start).count():0.0;
        const double active=good>1?std::chrono::duration<double>(last-first).count():0.0;
        const double throughput=seconds>0?good/seconds:0.0, steady=active>0?(good-1)/active:0.0;
        const unsigned not_observed=expected>good?expected-good:0;
        const bool pts_match=submitted_pts.size()==expected && submitted_pts==output_pts;
        const bool decode_gate=ok&&eos&&configured&&geometry_ok&&expected==EXPECTED_TEST_FRAMES&&
            submitted==expected&&good==expected&&errors==0&&discards==0&&pts_match&&steady>=60.0;
        const bool dma_gate=good>0&&fd_valid==good&&dma_confirmed==good;
        char out[2100];
        snprintf(out,sizeof out,"{\"status\":\"%s\",\"reason\":\"%s\",\"expected_frames\":%u,\"demux_packets_submitted\":%u,\"decoded_frames\":%u,\"unobserved_frames\":%u,\"error_frames\":%u,\"discard_frames\":%u,\"pts_match\":%s,\"fd_valid_frames\":%u,\"dmabuf_evidence_frames\":%u,\"distinct_buffer_ids\":%zu,\"pool_buffer_limit\":%u,\"eos\":%s,\"linear_nv12_candidate\":%s,\"active_decode_fps\":%.3f,\"elapsed_feed_drain_s\":%.3f,\"feed_drain_fps\":%.3f,\"input_retries\":%u,\"output_timeouts\":%u,\"decode_gate\":%s,\"dmabuf_gate\":%s,\"rga_import\":\"%s\",\"rga_imported\":%u,\"rga_released\":%u,\"rga_avg_import_ms\":%.3f,\"scaled_frames\":%u,\"rga_avg_scale_ms\":%.3f,\"rga_max_scale_ms\":%.3f,\"sparse_pixel_validations\":%u,\"scaled_pixels_read_by_cpu\":%s}",
           ok?"completed":"failed",issue.c_str(),expected,submitted,good,not_observed,errors,discards,
           pts_match?"true":"false",fd_valid,dma_confirmed,dma_ids.size(),MAX_BUFFERS,eos?"true":"false",
           all_linear&&good?"true":"false",steady,seconds,throughput,transient_input,transient_output,
           decode_gate?"true":"false",dma_gate?"true":"false",!import_requested?"NOT_RUN":ok&&rga_imported==expected&&rga_released==expected?"PASS":"FAIL",
           rga_imported,rga_released,rga_imported?rga_import_ms/rga_imported:0.0,scaled,scaled?scale_ms/scaled:0.0,scale_max_ms,samples,samples?"true":"false");
        __android_log_print(ANDROID_LOG_INFO,TAG,"%s",out);return out;
    }
};
}
extern "C" JNIEXPORT jstring JNICALL
Java_io_github_linghanliu_mppprobe_ProbeActivity_decodeOnly(JNIEnv *env,jclass,jstring source) {
    if(!source)return env->NewStringUTF("{\"status\":\"failed\",\"reason\":\"no source\"}");
    const char *raw=env->GetStringUTFChars(source,nullptr);
    if(!raw)return nullptr;
    std::string path(raw);
    env->ReleaseStringUTFChars(source,raw);
    Probe p;bool ok=!cancelled.load(std::memory_order_relaxed)&&p.open(path.c_str())&&p.run();
    if(cancelled.load(std::memory_order_relaxed) && p.issue.empty()){p.issue="cancelled";ok=false;}
    return env->NewStringUTF(p.result(ok).c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_linghanliu_mppprobe_ProbeActivity_prepareRun(JNIEnv*,jclass,jint phase) {
    test_rga.store(phase,std::memory_order_relaxed);
    cancelled.store(false,std::memory_order_relaxed);
}
extern "C" JNIEXPORT void JNICALL
Java_io_github_linghanliu_mppprobe_ProbeActivity_cancelRun(JNIEnv*,jclass) {
    cancelled.store(true,std::memory_order_relaxed);
}
