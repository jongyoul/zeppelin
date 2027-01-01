describe('Controller: ResultCtrl', function() {
  beforeEach(angular.mock.module('zeppelinWebApp'));

  let scope;
  let controller;
  let resultMock = {
  };
  let configMock = {
  };
  let paragraphMock = {
    id: 'p1',
    results: {
      msg: [],
    },
  };
  let route = {
    current: {
      pathParams: {
        noteId: 'noteId',
      },
    },
  };

  beforeEach(inject(function($controller, $rootScope) {
    scope = $rootScope.$new();
    scope.$parent = $rootScope.$new(true, $rootScope);
    scope.$parent.paragraph = paragraphMock;

    controller = $controller('ResultCtrl', {
      $scope: scope,
      $route: route,
    });

    scope.init(resultMock, configMock, paragraphMock, 1);
  }));

  it('scope should be initialized', function() {
    expect(scope).toBeDefined();
    expect(controller).toBeDefined();
  });

  describe('terminal authorization relay', function() {
    let terminalScope;
    let httpBackend;
    let browserWindow;
    let terminalIframe;
    let terminalContainer;
    let terminalTimeout;
    const terminalParagraph = {
      id: 'paragraph-1',
      results: {msg: [{type: 'ANGULAR', data: ''}]},
    };

    beforeEach(inject(function($controller, $rootScope, $httpBackend, $window, $timeout) {
      httpBackend = $httpBackend;
      browserWindow = $window;
      terminalTimeout = $timeout;
      httpBackend.whenGET(/\/api\/helium\//).respond(200, {body: []});
      terminalScope = $rootScope.$new();
      terminalScope.$parent.paragraph = terminalParagraph;
      $controller('ResultCtrl', {
        $scope: terminalScope,
        $route: {current: {pathParams: {noteId: 'note-1'}}},
        baseUrlSrv: {getRestApiBase: function() { return '/api'; }},
        heliumService: {
          getVisualizationCachedPackages: function() { return []; },
          getVisualizationCachedPackageOrder: function() { return []; },
        },
      });
      terminalScope.init(terminalParagraph.results.msg[0], {}, terminalParagraph, 0);
      terminalContainer = browserWindow.document.createElement('div');
      terminalContainer.id = 'pparagraph-1_0_angular';
      terminalIframe = browserWindow.document.createElement('iframe');
      terminalIframe.setAttribute('data-zeppelin-terminal', 'true');
      Object.defineProperty(terminalIframe, 'src', {
        configurable: true,
        writable: true,
        value: terminalUrl('challenge-1'),
      });
      terminalContainer.appendChild(terminalIframe);
      browserWindow.document.body.appendChild(terminalContainer);
    }));

    afterEach(function() {
      if (terminalScope && !terminalScope.$$destroyed) {
        terminalScope.$destroy();
      }
      if (terminalContainer && terminalContainer.parentNode) {
        terminalContainer.parentNode.removeChild(terminalContainer);
      }
      httpBackend.verifyNoOutstandingExpectation();
      httpBackend.verifyNoOutstandingRequest();
    });

    function terminalUrl(challenge) {
      return browserWindow.location.origin + '/terminal/#noteId=note-1' +
        '&paragraphId=paragraph-1&challenge=' + challenge;
    }

    function request(challenge) {
      return {
        type: 'ZEPPELIN_TERMINAL_AUTH_REQUEST',
        noteId: 'note-1',
        paragraphId: 'paragraph-1',
        challenge: challenge,
      };
    }

    function dispatch(data, origin) {
      browserWindow.dispatchEvent(new browserWindow.MessageEvent('message', {
        data: data,
        origin: origin || new browserWindow.URL(terminalIframe.src).origin,
        source: terminalIframe.contentWindow,
      }));
    }

    it('posts a proof only to the exact iframe origin and context', function() {
      spyOn(terminalIframe.contentWindow, 'postMessage');
      dispatch(request('challenge-1'), 'https://invalid.example');
      dispatch(Object.assign({}, request('challenge-1'), {paragraphId: 'other'}));
      expect(terminalIframe.contentWindow.postMessage).not.toHaveBeenCalled();

      httpBackend.expectPOST(
        '/api/notebook/note-1/paragraph/paragraph-1/terminal-auth',
        {challenge: 'challenge-1'}
      ).respond(200, {body: 'proof-1'});
      dispatch(request('challenge-1'));
      expect(terminalIframe.contentWindow.postMessage).toHaveBeenCalledWith({
        type: 'ZEPPELIN_TERMINAL_AUTH_PENDING',
        noteId: 'note-1', paragraphId: 'paragraph-1', challenge: 'challenge-1',
      }, new browserWindow.URL(terminalIframe.src).origin);
      httpBackend.flush();
      expect(terminalIframe.contentWindow.postMessage).toHaveBeenCalledWith({
        type: 'ZEPPELIN_TERMINAL_AUTH_RESPONSE',
        noteId: 'note-1', paragraphId: 'paragraph-1', challenge: 'challenge-1',
        proof: 'proof-1',
      }, new browserWindow.URL(terminalIframe.src).origin);
    });

    it('deduplicates retries and drops a proof after the iframe changes', function() {
      spyOn(terminalIframe.contentWindow, 'postMessage');
      httpBackend.expectPOST(
        '/api/notebook/note-1/paragraph/paragraph-1/terminal-auth',
        {challenge: 'challenge-1'}
      ).respond(200, {body: 'stale-proof'});
      dispatch(request('challenge-1'));
      dispatch(request('challenge-1'));
      terminalIframe.src = terminalUrl('challenge-2');
      httpBackend.flush();

      const proofMessages = terminalIframe.contentWindow.postMessage.calls.allArgs()
        .filter(function(args) {
          return args[0].type === 'ZEPPELIN_TERMINAL_AUTH_RESPONSE';
        });
      expect(proofMessages.length).toBe(0);
    });

    it('reports a failed authorization only once across retries', function() {
      spyOn(terminalIframe.contentWindow, 'postMessage');
      httpBackend.expectPOST(
        '/api/notebook/note-1/paragraph/paragraph-1/terminal-auth',
        {challenge: 'challenge-1'}
      ).respond(403, {});
      dispatch(request('challenge-1'));
      dispatch(request('challenge-1'));
      httpBackend.flush();
      dispatch(request('challenge-1'));

      const errors = terminalIframe.contentWindow.postMessage.calls.allArgs()
        .filter(function(args) {
          return args[0].type === 'ZEPPELIN_TERMINAL_AUTH_ERROR';
        });
      expect(errors.length).toBe(1);
    });

    it('retries only the explicit registration-pending response', function() {
      spyOn(terminalIframe.contentWindow, 'postMessage');
      httpBackend.expectPOST(
        '/api/notebook/note-1/paragraph/paragraph-1/terminal-auth',
        {challenge: 'challenge-1'}
      ).respond(409, {});
      dispatch(request('challenge-1'));
      httpBackend.flush();

      const errors = terminalIframe.contentWindow.postMessage.calls.allArgs()
        .filter(function(args) {
          return args[0].type === 'ZEPPELIN_TERMINAL_AUTH_ERROR';
        });
      expect(errors.length).toBe(0);
      httpBackend.expectPOST(
        '/api/notebook/note-1/paragraph/paragraph-1/terminal-auth',
        {challenge: 'challenge-1'}
      ).respond(200, {body: 'proof-after-registration'});
      terminalTimeout.flush(250);
      httpBackend.flush();
      expect(terminalIframe.contentWindow.postMessage).toHaveBeenCalledWith({
        type: 'ZEPPELIN_TERMINAL_AUTH_RESPONSE',
        noteId: 'note-1', paragraphId: 'paragraph-1', challenge: 'challenge-1',
        proof: 'proof-after-registration',
      }, new browserWindow.URL(terminalIframe.src).origin);
    });
  });
});
