// Feed identical absolute pixel coordinates to a wide dispatch and 512-wide slices.
// Input and output use the production RGBA16F ABI.
#include "vulkan_engine.h"
#include <vector>
#include <cstdio>
#include <chrono>
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstring>
#include <GLES3/gl3.h>
#include <EGL/egl.h>
#include <fstream>
#include <sstream>
static GLuint setup() {
    auto display=eglGetDisplay(EGL_DEFAULT_DISPLAY);
    EGLint a,b;
    assert(eglInitialize(display,&a,&b));
    EGLConfig cfg;
    EGLint n;
    EGLint attribs[]={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,EGL_NONE};
    assert(eglChooseConfig(display,attribs,&cfg,1,&n)&&n);
    EGLint ctxattrs[]={EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    auto ctx=eglCreateContext(display,cfg,EGL_NO_CONTEXT,ctxattrs);
    EGLint sz[]={EGL_WIDTH,1,EGL_HEIGHT,1,EGL_NONE};
    auto surf=eglCreatePbufferSurface(display,cfg,sz);
    assert(eglMakeCurrent(display,surf,surf,ctx));
    fprintf(stderr,"%s %s\n",glGetString(GL_RENDERER),glGetString(GL_VERSION));
    GLuint prog=glCreateProgram();
    auto add=[&](GLenum type,const char *src){
        GLuint id=glCreateShader(type);
        glShaderSource(id,1,&src,nullptr);
        glCompileShader(id);
        GLint ok;
        glGetShaderiv(id,GL_COMPILE_STATUS,&ok);
        if (!ok) {char log[4096]; glGetShaderInfoLog(id,sizeof(log),nullptr,log);fprintf(stderr,"%s",log);std::abort();}
        glAttachShader(prog,id);
    };
    add(GL_VERTEX_SHADER,"#version 300 es\nvoid main(){gl_Position=vec4(gl_VertexID==1?3.:-1.,gl_VertexID==2?3.:-1.,0.,1.);}");
    std::ifstream file("app/src/main/resources/silverlab/grain.glsl");
    std::ostringstream s;
    s<<"#version 300 es\nprecision highp float;precision highp int;\n"<<file.rdbuf()<<R"(
    uniform vec4 model;
    uniform vec4 grid;
    uniform int mono;
    uniform int width;
    uniform int y0;
    layout(location=0) out uvec4 packedValue;
    void main() {
        int idx=int(gl_FragCoord.y)*width+int(gl_FragCoord.x);
        vec3 d=vec3(unpackHalf2x16(uint(0x3000+(idx%768)*4)).x);
        vec3 delta=grainResidual(grainDelta(d,gl_FragCoord.xy+vec2(0,y0),grid,model,16,mono!=0));
        packedValue=uvec4(packHalf2x16(delta.xy),packHalf2x16(vec2(delta.z,0)),0u,0u);
    })";
    add(GL_FRAGMENT_SHADER,s.str().c_str());
    glLinkProgram(prog);
    GLint ok; glGetProgramiv(prog,GL_LINK_STATUS,&ok);assert(ok);
    glUseProgram(prog);
    return prog;
}
static void compareGL(GLuint prog,int width,int height,const silverlab::GrainDirUniforms& u,const std::vector<uint64_t>& wide){
    GLuint tex,fbo;
    glGenTextures(1,&tex);
    glBindTexture(GL_TEXTURE_2D,tex);
    glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA32UI,width,height);
    glGenFramebuffers(1,&fbo);
    glBindFramebuffer(GL_FRAMEBUFFER,fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,tex,0);
    assert(glCheckFramebufferStatus(GL_FRAMEBUFFER)==GL_FRAMEBUFFER_COMPLETE);
    glViewport(0,0,width,height);
    glUniform1i(glGetUniformLocation(prog,"y0"),u.reserved[1]);
    glUniform1i(glGetUniformLocation(prog,"width"),width);
    glUniform1i(glGetUniformLocation(prog,"mono"),u.isMonochrome);
    glUniform4fv(glGetUniformLocation(prog,"model"),1,u.model);
    glUniform4f(glGetUniformLocation(prog,"grid"),0,0,u.grid[2],u.grid[3]);
    glDrawArrays(GL_TRIANGLES,0,3);
    std::vector<uint64_t> out(wide.size()*2);
    glReadPixels(0,0,width,height,GL_RGBA_INTEGER,GL_UNSIGNED_INT,out.data());
    assert(!glGetError());
    int diff=0,numeric=0;
    float worst=0;
    for(size_t i=0;i<wide.size();++i) if(wide[i]!=out[2*i]){
        ++diff;
        float peak=0;
        for(int c=0;c<3;c++){
            __fp16 a,b;
            uint16_t x=wide[i]>>(16*c),y=out[2*i]>>(16*c);
            std::memcpy(&a,&x,2);std::memcpy(&b,&y,2);
            peak=std::max(peak,std::abs(float(a)-float(b)));
        }
        worst=std::max(worst,peak);
        if(peak>0.00025f) fprintf(stderr,"i=%zu d=%zu peak=%g\n",i,i%768,peak);
        if(peak>0) numeric++;
    }
    printf("GL vs Vulkan packed diff=%d numeric=%d worst=%g\n",diff,numeric,worst);
    fflush(stdout);
    if(worst>1.f/4096.f) std::abort();
    glDeleteFramebuffers(1,&fbo);glDeleteTextures(1,&tex);
}
using namespace silverlab;
int main() {
    auto prog=setup();
    auto &gpu=VulkanEngine::instance();
    auto caps=gpu.probe();
    fprintf(stderr,"%s\n",caps.summary.c_str());
    if(!caps.available) return 1;
    const int width=4656, height=117;
    using Pixel=uint64_t;
    std::vector<Pixel> input(width*height), wide(input.size()), tiled(input.size());
    for (int i=0;i<width*height;++i) {
        auto d=uint64_t(0x3000+(i%768)*4);
        input[i]=d|(d<<16)|(d<<32);
    }
    for (int mode : {0,1,-1,-2,2}) {
        GrainDirUniforms u{};
        u.rayCount=16;
        u.isMonochrome=mode==1 || mode==2;
        u.reserved[1]=3440;
        u.grid[2]=0.84369f; u.grid[3]=0.84369f;
        u.model[0]=mode<0?.03f:.18f;
        u.model[1]=.4f; u.model[2]=.12f; u.model[3]=mode==1?2.3f:(mode==2?0.f:float(mode));
        auto run=[&](int size,std::vector<Pixel>& dst){
            auto t=std::chrono::steady_clock::now();
            for(int x=0;x<width;x+=size) {
                int w=std::min(width-x,size);
                std::vector<Pixel> in(w*height),out(w*height);
                for(int y=0;y<height;y++) std::copy_n(&input[y*width+x],w,&in[y*w]);
                u.reserved[0]=x;
                if(!gpu.runUltraGrainDirField(in.data(),w,height,u,out.data(),{})) std::abort();
                for(int y=0;y<height;y++) std::copy_n(&out[y*w],w,&dst[y*width+x]);
            }
            return std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-t).count();
        };
        run(width,wide);
        double a=run(512,tiled), b=run(width,wide);
        int diff=0,active=0;
        for(int i=0;i<width*height;i++) {diff+=wide[i]!=tiled[i];active+=wide[i]!=0;}
        printf("mode=%d pixels=%d active=%d diff=%d split=%.2f wide=%.2f ms\n",mode,width*height,active,diff,a,b);
        compareGL(prog,width,height,u,wide);
        if(diff || !active) return 2;
    }
}
