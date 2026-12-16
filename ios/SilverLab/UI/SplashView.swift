import SwiftUI

struct SplashView: View {
    let onFinished: () -> Void
    @State private var progress: CGFloat = 0
    @State private var spin: Double = 0
    @State private var opacity: Double = 1

    var body: some View {
        ZStack {
            Color(red: 0.043, green: 0.043, blue: 0.051).ignoresSafeArea()

            // Safelight radial glow + rotating 6-blade mechanical iris
            Circle()
                .fill(
                    RadialGradient(
                        colors: [
                            Color(red: 0.91, green: 0.55, blue: 0.31).opacity(0.25 * progress),
                            Color.clear
                        ],
                        center: .center,
                        startRadius: 10,
                        endRadius: 210
                    )
                )
                .offset(y: -40)

            ZStack {
                Circle()
                    .stroke(Color(red: 0.15, green: 0.97, blue: 0.78).opacity(0.30 * progress), lineWidth: 1.5)
                    .frame(width: 144, height: 144)
                Circle()
                    .stroke(Color(red: 0.91, green: 0.55, blue: 0.31).opacity(0.75 * progress), lineWidth: 3)
                    .frame(width: 120, height: 120)
                ForEach(0..<6, id: \.self) { i in
                    Rectangle()
                        .fill(Color(red: 0.91, green: 0.55, blue: 0.31).opacity(0.85 * progress))
                        .frame(width: 2.5, height: 42)
                        .offset(x: 18, y: -16)
                        .rotationEffect(.degrees(Double(i) * 60 + spin))
                }
            }
            .offset(y: -45)

            VStack(spacing: 8) {
                Spacer().frame(height: 150)
                Text("SILVERLAB")
                    .font(.system(size: 28, weight: .bold, design: .monospaced))
                    .tracking(8)
                    .foregroundColor(Color(red: 0.91, green: 0.55, blue: 0.31))
                Text(AppStrings.shared.tr("PHYSICAL SILVER-HALIDE EMULSION ENGINE", "ФИЗИЧЕСКИЙ ДВИЖОК ПЛЁНОЧНОЙ ЭМУЛЬСИИ"))
                    .font(.system(size: 10, design: .monospaced))
                    .tracking(1.5)
                    .foregroundColor(Color(white: 0.72))
                Text("v0.40.1 • iOS METAL • BAYER RAW / PRORAW")
                    .font(.system(size: 9, design: .monospaced))
                    .foregroundColor(Color(red: 0.15, green: 0.97, blue: 0.78).opacity(0.85))
            }
            .opacity(progress)
        }
        .opacity(opacity)
        .onTapGesture { onFinished() }
        .onAppear {
            withAnimation(.easeOut(duration: 0.72)) { progress = 1 }
            withAnimation(.linear(duration: 1.0)) { spin = 60 }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) {
                withAnimation(.easeOut(duration: 0.25)) { opacity = 0 }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.26) { onFinished() }
            }
        }
    }
}
