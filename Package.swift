// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "Shoal",
    platforms: [.iOS(.v15), .macOS(.v12), .tvOS(.v15), .watchOS(.v8)],
    products: [.library(name: "Shoal", targets: ["Shoal"])],
    targets: [
        // The Swift package lives in swift/; the manifest sits at the root so Swift Package Manager can find it.
        .target(name: "Shoal", path: "swift/Sources/Shoal"),
        .testTarget(name: "ShoalTests", dependencies: ["Shoal"], path: "swift/Tests/ShoalTests"),
    ]
)
