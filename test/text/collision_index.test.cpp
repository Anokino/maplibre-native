#include <mln/layout/symbol_projection.hpp>
#include <mln/map/tile_projector.hpp>
#include <mln/map/transform_state.hpp>
#include <mln/renderer/buckets/symbol_bucket.hpp>
#include <mln/test/util.hpp>
#include <mln/text/collision_index.hpp>
#include <mln/util/constants.hpp>
#include <mln/math/angles.hpp>
#include <mln/util/math.hpp>

#include <optional>
#include <string>
#include <vector>

using namespace mln;

namespace {

// A steeply pitched camera, as navigation apps use: ground points far behind it, mirrored through the camera,
// project into the upper half of the viewport.
TransformState pitchedCamera() {
    TransformState state;
    state.setSize({512, 512});
    state.setMaxPitch(util::deg2rad(85.0));
    state.setLatLngZoom(LatLng(0, 0), 16);
    state.setPitch(util::deg2rad(80.0));
    return state;
}

// Tile 16/32768/32768: its top-left corner is lat 0, lng 0, the map center.
const UnwrappedTileID centerTile(16, 32768, 32768);

const std::string sourceLayer = "layer";
const std::string bucketName = "bucket";

PlacedFeatureResult placePoint(CollisionIndex& index,
                               const TransformState& state,
                               const Point<float>& anchor,
                               bool allowOverlap) {
    const TileProjector projector(state, centerTile);
    const LabelPlaneProjector labelPlane(projector, false, false, 1.0f);
    const RefIndexedSubfeature subfeature(0, sourceLayer, bucketName, 0);
    CollisionFeature feature(
        GeometryCoordinates{}, Anchor(anchor.x, anchor.y, 0, 0), std::nullopt, 1.0f, {}, subfeature, 0);
    feature.boxes = {CollisionBox(anchor, -10, -10, 10, 10)};
    const PlacedSymbol symbol(
        anchor, 0, 16, 16, {{0, 0}}, WritingModeType::Horizontal, GeometryCoordinates{}, {}, std::nullopt);
    std::vector<ProjectedCollisionBox> boxes;
    return index.placeFeature(feature,
                              std::nullopt,
                              {0, 0},
                              projector,
                              labelPlane,
                              1.0f,
                              symbol,
                              1.0f,
                              16.0f,
                              allowOverlap,
                              false,
                              false,
                              false,
                              std::nullopt,
                              std::nullopt,
                              boxes);
}

} // namespace

TEST(CollisionIndex, PlacesALabelInFrontOfTheCamera) {
    const TransformState state = pitchedCamera();
    CollisionIndex index(state, MapMode::Continuous);
    const auto result = placePoint(index, state, {0, 0}, false);
    EXPECT_TRUE(result.placed);
    EXPECT_FALSE(result.occluded);
}

TEST(CollisionIndex, HidesALabelBehindTheCamera) {
    const TransformState state = pitchedCamera();
    ASSERT_GT(state.getPitch(), util::deg2rad(75.0));
    const TileProjector projector(state, centerTile);

    // Walk south (behind the camera, which looks north) to a point behind it whose mirrored projection lands on
    // the screen: before the fix, such labels were drawn in the sky.
    std::optional<Point<float>> behind;
    for (int step = 1; step <= 400 && !behind; ++step) {
        const Point<float> point{0.0f, static_cast<float>(step) * util::EXTENT / 4.0f};
        const auto projected = projector.project({point.x, point.y});
        if (projected.signedDistanceFromCamera < 0 && std::abs(projected.point.x) < 0.9 &&
            std::abs(projected.point.y) < 0.9) {
            behind = point;
        }
    }
    ASSERT_TRUE(behind.has_value());

    CollisionIndex index(state, MapMode::Continuous);
    for (const bool allowOverlap : {false, true}) {
        const auto result = placePoint(index, state, *behind, allowOverlap);
        EXPECT_FALSE(result.placed) << allowOverlap;
        EXPECT_TRUE(result.occluded) << allowOverlap;
    }
}
