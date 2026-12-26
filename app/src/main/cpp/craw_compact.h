// SPDX-License-Identifier: Apache-2.0
// Android FD/session adapter for the upstream craw_compact lossless container algorithm.
#pragma once
#include <cstdint>
#include <memory>
#include <string>
namespace crs::compact {
struct Report {
    uint64_t frames=0,compactFrames=0,retainedFrames=0,chunks=0,sourceBytes=0,outputBytes=0;
    int sourceCodec=0;
};
struct Progress {bool done=false,verifying=false;double fraction=0;Report report;};
class Session {
public:
    virtual ~Session()=default;
    virtual Progress step()=0;
};
std::unique_ptr<Session> convert(int sourceFd,int outputFd,unsigned threads);
std::unique_ptr<Session> verify(int sourceFd,int compactFd,unsigned threads);
// RAW Lite: frames are HEVC pictures. The caller decodes them; this side turns the
// pictures back into RAW and writes a normal Dense take around them.
struct LiteInfo {int width=0,height=0;size_t frames=0,maxPacket=0;};
class LiteSession {
public:
    virtual ~LiteSession()=default;
    virtual LiteInfo info()const=0;
    virtual size_t packet(size_t frame,uint8_t* out,size_t capacity)=0;
    // Next picture in order: 10-bit samples in the high bits (P010), stride in samples.
    virtual void picture(const uint16_t* luma,size_t stride)=0;
    virtual Progress finish()=0;
};
std::unique_ptr<LiteSession> convertLite(int sourceFd,int outputFd,unsigned threads);
constexpr int kRawLiteCodec=100; // in reports only; never a CRAW frame codec
std::string json(const Progress& progress);
}
