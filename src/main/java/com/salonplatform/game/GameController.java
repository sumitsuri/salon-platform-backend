package com.salonplatform.game;

import com.salonplatform.dto.ApiResponse;
import com.salonplatform.game.GameDtos.*;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class GameController {

    private final GameService game;

    @GetMapping("/staff-portal/game")
    public ApiResponse<StaffGame> mine() {
        return ApiResponse.ok(game.staffGame(lang()));
    }

    @PostMapping("/staff-portal/game/join")
    public ApiResponse<StaffGame> join() {
        game.join();
        return ApiResponse.ok(game.staffGame(lang()));
    }

    @PostMapping("/staff-portal/game/leave")
    public ApiResponse<StaffGame> leave() {
        game.leave();
        return ApiResponse.ok(game.staffGame(lang()));
    }

    @GetMapping("/staff-portal/game/lessons/{key}")
    public ApiResponse<LessonView> lesson(@PathVariable String key) {
        return ApiResponse.ok(game.lesson(key, lang()));
    }

    @PostMapping("/staff-portal/game/lessons/{key}/quiz")
    public ApiResponse<QuizResult> quiz(@PathVariable String key, @Valid @RequestBody QuizRequest request) {
        return ApiResponse.ok(game.answerQuiz(key, request.answers()));
    }

    @PostMapping("/staff-portal/game/rewards/{id}/confirm")
    public ApiResponse<StaffGame> confirm(@PathVariable UUID id) {
        game.confirmReceived(id);
        return ApiResponse.ok(game.staffGame(lang()));
    }

    @GetMapping("/game/branches/{branchId}")
    public ApiResponse<Board> board(@PathVariable UUID branchId) {
        return ApiResponse.ok(game.board(branchId));
    }

    @PutMapping("/game/branches/{branchId}/settings")
    public ApiResponse<Board> settings(@PathVariable UUID branchId, @Valid @RequestBody SettingsRequest request) {
        game.saveSettings(branchId, request);
        return ApiResponse.ok(game.board(branchId));
    }

    @PostMapping("/game/branches/{branchId}/payouts")
    public ApiResponse<Board> give(@PathVariable UUID branchId, @Valid @RequestBody PayoutRequest request) {
        game.give(branchId, request);
        return ApiResponse.ok(game.board(branchId));
    }

    @GetMapping("/game/lessons")
    public ApiResponse<List<LessonReview>> lessons() {
        return ApiResponse.ok(game.lessonsForReview());
    }

    @PutMapping("/game/lessons/{key}/approval")
    public ApiResponse<List<LessonReview>> approve(@PathVariable String key, @RequestParam boolean approved) {
        game.approveLesson(key, approved);
        return ApiResponse.ok(game.lessonsForReview());
    }

    private static String lang() {
        return LocaleContextHolder.getLocale().getLanguage();
    }
}
